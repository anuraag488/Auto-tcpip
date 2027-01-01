package anu.autotcpip

import android.content.Context
import android.net.Uri
import anu.autotcpip.installer.AdbInstallSessionCoordinator
import anu.autotcpip.installer.PackageBundlePreparer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

data class InstallOptions(
    val setPlayStoreInstaller: Boolean = true,
    val allowDowngrade: Boolean = false,
    val allowTestOnly: Boolean = true,
    val grantRuntimePermissions: Boolean = false,
    val bypassLowTargetSdk: Boolean = false,
    val installAllSplits: Boolean = false
)

data class StagedApkItem(
    val splitName: String,
    val sourceLabel: String,
    val sizeBytes: Long,
    val sourceUri: Uri? = null,
    val localFile: File? = null,
    val zipEntry: ZipEntryMeta? = null,
    val isBaseCandidate: Boolean = false
) {
    fun openInputStream(context: Context, zipArchive: ZipArchiveSource?): InputStream {
        return when {
            localFile != null -> FileInputStream(localFile)
            sourceUri != null -> {
                context.contentResolver.openInputStream(sourceUri)
                    ?: error("Unable to open stream for $sourceLabel")
            }
            zipEntry != null && zipArchive != null -> zipArchive.openEntry(zipEntry)
            else -> error("Invalid APK source for $sourceLabel")
        }
    }
}

data class StagedObbItem(
    val packageName: String,
    val fileName: String,
    val sizeBytes: Long,
    val zipEntry: ZipEntryMeta
)

data class PreparedPackageBundle(
    val workDir: File?,
    val zipArchive: ZipArchiveSource?,
    val displayTitle: String,
    val formatLabel: String,
    val variantSummary: String?,
    val appLabel: String?,
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?,
    val allApks: List<StagedApkItem>,
    val filteredApks: List<StagedApkItem>,
    val obbFiles: List<StagedObbItem>,
    val skippedSplitsCount: Int
) {
    fun cleanup() {
        runCatching { zipArchive?.close() }
        runCatching { workDir?.deleteRecursively() }
    }
}

data class InstalledPackageSnapshot(
    val versionName: String?,
    val versionCode: Long
)

data class InstallResult(
    val success: Boolean,
    val packageName: String?,
    val message: String,
    val selfUpdateDetached: Boolean = false,
    val adbUnavailable: Boolean = false,
    val awaitingUserConfirmation: Boolean = false,
    val usedFallbackSession: Boolean = false
)

object AdbPackageInstaller {

    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    const val PLAY_STORE_PACKAGE = "com.android.vending"

    fun getInstalledPackageSnapshot(context: Context, packageName: String?): InstalledPackageSnapshot? {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val info = context.applicationContext.packageManager.getPackageInfoCompat(pkg, 0L)
            InstalledPackageSnapshot(
                versionName = info.versionName?.trim()?.takeIf { it.isNotEmpty() },
                versionCode = info.longVersionCode
            )
        }.getOrNull()
    }

    fun formatVersionTransition(
        previous: InstalledPackageSnapshot?,
        newVersionName: String?,
        newVersionCode: Long?
    ): String? {
        val cleanNewName = newVersionName?.trim()?.takeIf { it.isNotEmpty() }
        if (previous == null) {
            return when {
                cleanNewName != null -> "v$cleanNewName"
                newVersionCode != null -> "build $newVersionCode"
                else -> null
            }
        }

        val oldName = previous.versionName?.trim()?.takeIf { it.isNotEmpty() }
        val oldCode = previous.versionCode

        return when {
            oldName != null && cleanNewName != null && oldName != cleanNewName ->
                "v$oldName → v$cleanNewName"
            oldName != null && cleanNewName != null && newVersionCode != null && oldCode != newVersionCode ->
                "v$cleanNewName ($oldCode → $newVersionCode)"
            cleanNewName != null ->
                "v$cleanNewName"
            oldName != null && newVersionCode != null && oldCode != newVersionCode ->
                "v$oldName ($oldCode → $newVersionCode)"
            newVersionCode != null && oldCode != newVersionCode ->
                "build $oldCode → $newVersionCode"
            oldName != null ->
                "v$oldName"
            newVersionCode != null ->
                "build $newVersionCode"
            else ->
                "build $oldCode"
        }
    }

    fun resolveInstalledAppLabel(context: Context, packageName: String?): String? {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val pm = context.applicationContext.packageManager
            val appInfo = pm.getApplicationInfoCompat(pkg, 0L)
            pm.getApplicationLabel(appInfo)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun cleanupBundleAsync(bundle: PreparedPackageBundle?) {
        if (bundle == null) return
        cleanupScope.launch {
            bundle.cleanup()
        }
    }

    fun cleanupTempDirsAsync(context: Context, deleteAll: Boolean = false) {
        val appContext = context.applicationContext
        cleanupScope.launch {
            if (deleteAll) {
                runCatching { File(appContext.cacheDir, "installer_tmp").deleteRecursively() }
            } else {
                cleanupStaleTempDirs(appContext)
            }
        }
    }

    fun cleanupStaleTempDirs(context: Context) {
        val baseDir = File(context.cacheDir, "installer_tmp")
        if (!baseDir.exists()) return
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        baseDir.listFiles()?.forEach { dir ->
            if (dir.lastModified() < cutoff) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    /**
     * Lightweight zero-copy peek to read the target packageName from APK/bundle URIs
     * so Skip-UI selected-package filtering works reliably without copying archives.
     */
    suspend fun peekPackageName(
        context: Context,
        uris: List<Uri>
    ): String? = PackageBundlePreparer.peekPackageName(context, uris)

    suspend fun prepareFromUris(
        context: Context,
        uris: List<Uri>,
        onLog: (String) -> Unit
    ): PreparedPackageBundle = PackageBundlePreparer.prepareFromUris(context, uris, onLog)

    suspend fun installBundle(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit,
        isBackgroundInstall: Boolean = false,
        restoreUsbDebugIfOriginallyOff: Boolean = true
    ): InstallResult = LocalAdbCommandRunner.withExclusiveAdbAccess(context) {
        AdbInstallSessionCoordinator.installBundleInternal(
            context = context,
            bundle = bundle,
            options = options,
            onProgress = onProgress,
            onLog = onLog,
            isBackgroundInstall = isBackgroundInstall,
            restoreUsbDebugIfOriginallyOff = restoreUsbDebugIfOriginallyOff
        )
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}
