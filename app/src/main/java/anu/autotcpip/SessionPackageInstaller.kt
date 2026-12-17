package anu.autotcpip

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

object SessionPackageInstaller {

    private const val TAG = "SessionPackageInstaller"
    private const val BUFFER_SIZE = 32 * 1024
    private const val COMMIT_WAIT_TIMEOUT_MS = 180_000L

    data class SessionMeta(
        val packageName: String?,
        val displayLabel: String,
        val isUpdate: Boolean,
        val previousVersionName: String?,
        val previousVersionCode: Long?,
        val targetVersionName: String?,
        val targetVersionCode: Long?,
        val confirmNotificationId: Int,
        val showResultNotification: Boolean = true
    )

    private data class ActiveWaiter(
        val deferred: CompletableDeferred<InstallResult>,
        val onUserConfirmation: ((Intent) -> Unit)?
    )

    private val waiters = ConcurrentHashMap<String, ActiveWaiter>()
    private val sessionMetas = ConcurrentHashMap<String, SessionMeta>()
    private val confirmIdSeq = AtomicInteger(3400)

    internal fun getSessionMeta(token: String): SessionMeta? = sessionMetas[token]

    internal fun removeSessionMeta(token: String): SessionMeta? = sessionMetas.remove(token)

    internal fun dispatchUserConfirmation(token: String, confirmIntent: Intent): Boolean {
        val waiter = waiters[token] ?: return false
        val handler = waiter.onUserConfirmation ?: return false
        return runCatching {
            handler(confirmIntent)
            true
        }.onFailure { err ->
            Log.w(TAG, "Interactive confirmation handler failed: ${err.message}")
        }.getOrDefault(false)
    }

    internal fun deliverFinalResult(
        token: String,
        result: InstallResult,
        keepMetaForLaterCompletion: Boolean = false
    ): Boolean {
        if (!keepMetaForLaterCompletion) {
            sessionMetas.remove(token)
        }
        val waiter = waiters.remove(token) ?: return false
        return waiter.deferred.complete(result)
    }

    suspend fun installBundle(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit,
        onUserConfirmation: ((Intent) -> Unit)?,
        existingSnapshot: InstalledPackageSnapshot? = null,
        showResultNotification: Boolean = true
    ): InstallResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val apksToInstall = if (options.installAllSplits) bundle.allApks else bundle.filteredApks
        if (apksToInstall.isEmpty()) {
            return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "No APK files selected for installation.",
                usedFallbackSession = true
            )
        }

        if (!appContext.packageManager.canRequestPackageInstalls()) {
            return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "Enable 'Install unknown apps' permission for ${appContext.packageName} to install without ADB.",
                usedFallbackSession = true
            )
        }

        val totalBytes = apksToInstall.sumOf { it.sizeBytes }
        var writtenSoFar = 0L

        if (options.allowDowngrade || options.grantRuntimePermissions || options.bypassLowTargetSdk || options.setPlayStoreInstaller) {
            onLog("Note: Android PackageInstaller ignores ADB-only flags (-i/-d/-g/--bypass-low-target-sdk-block).")
        }
        if (bundle.obbFiles.isNotEmpty()) {
            onLog("Note: ${bundle.obbFiles.size} OBB expansion file(s) cannot be copied without ADB.")
        }

        val preExisting = existingSnapshot
            ?: AdbPackageInstaller.getInstalledPackageSnapshot(appContext, bundle.packageName)
        val isUpdate = preExisting != null

        val packageInstaller = appContext.packageManager.packageInstaller
        val token = UUID.randomUUID().toString()
        val displayLabel = bundle.appLabel
            ?: AdbPackageInstaller.resolveInstalledAppLabel(appContext, bundle.packageName)
            ?: bundle.packageName
            ?: bundle.displayTitle

        val deferred = CompletableDeferred<InstallResult>()
        waiters[token] = ActiveWaiter(deferred, onUserConfirmation)
        sessionMetas[token] = SessionMeta(
            packageName = bundle.packageName,
            displayLabel = displayLabel,
            isUpdate = isUpdate,
            previousVersionName = preExisting?.versionName,
            previousVersionCode = preExisting?.versionCode,
            targetVersionName = bundle.versionName,
            targetVersionCode = bundle.versionCode,
            confirmNotificationId = confirmIdSeq.getAndIncrement(),
            showResultNotification = showResultNotification
        )

        var sessionId = -1
        var session: PackageInstaller.Session? = null
        var committed = false

        try {
            onProgress(5, "Creating Android PackageInstaller session...")
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                if (totalBytes > 0L) setSize(totalBytes)
                bundle.packageName?.takeIf { it.isNotBlank() }?.let { setAppPackageName(it) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)
                }
            }

            sessionId = packageInstaller.createSession(params)
            onLog("Created Android PackageInstaller session [$sessionId] (no ADB/root/Shizuku).")
            AdbLogStore.logDebug(appContext, "Installer", "PackageInstaller.createSession ($displayLabel)", "Created session [$sessionId] (${apksToInstall.size} APK(s))", exitCode = 0)
            session = packageInstaller.openSession(sessionId)

            val buf = ByteArray(BUFFER_SIZE)
            for ((idx, item) in apksToInstall.withIndex()) {
                coroutineContext.ensureActive()
                val label = "${item.sourceLabel} (${AdbPackageInstaller.formatBytes(item.sizeBytes)})"
                onLog("Writing [${idx + 1}/${apksToInstall.size}] $label...")

                val inputStream: InputStream = when {
                    item.localFile != null -> FileInputStream(item.localFile)
                    item.sourceUri != null -> {
                        appContext.contentResolver.openInputStream(item.sourceUri)
                            ?: error("Unable to open stream for ${item.sourceLabel}")
                    }
                    item.zipEntry != null && bundle.zipArchive != null -> {
                        bundle.zipArchive.openEntry(item.zipEntry)
                    }
                    else -> error("Invalid APK source for ${item.sourceLabel}")
                }

                val sizeHint = if (item.sizeBytes > 0L) item.sizeBytes else -1L
                session.openWrite(item.splitName, 0L, sizeHint).use { out ->
                    inputStream.use { input ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read == 0) continue
                            out.write(buf, 0, read)
                            writtenSoFar += read
                            val pct = if (totalBytes > 0L) {
                                (5 + ((writtenSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                            } else {
                                50
                            }
                            onProgress(pct, "Writing [${idx + 1}/${apksToInstall.size}] ${item.sourceLabel} ($pct%)...")
                        }
                    }
                    session.fsync(out)
                }
            }

            val isSelfUpdate = !bundle.packageName.isNullOrBlank() &&
                bundle.packageName.equals(appContext.packageName, ignoreCase = true)
            if (isSelfUpdate) {
                val prevVer = readCurrentSelfVersionLabel(appContext)
                val targetVer = formatVersionLabel(bundle.versionName, bundle.versionCode)
                AdbConnectionManager.markSelfUpdatePending(appContext, prevVer, targetVer)
            }

            onProgress(94, "Committing session (confirm system prompt if shown)...")
            onLog("Committing Android PackageInstaller session [$sessionId]...")

            val callbackIntent = Intent(appContext, SessionInstallResultReceiver::class.java).apply {
                action = SessionInstallResultReceiver.ACTION_INSTALL_RESULT
                putExtra(SessionInstallResultReceiver.EXTRA_TOKEN, token)
            }
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                sessionId,
                callbackIntent,
                piFlags
            )

            session.commit(pendingIntent.intentSender)
            committed = true
            runCatching { session.close() }
            session = null

            val result = withTimeoutOrNull(COMMIT_WAIT_TIMEOUT_MS) {
                deferred.await()
            }

            if (result == null) {
                waiters.remove(token)
                sessionMetas.remove(token)
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = "Timed out waiting for Android PackageInstaller confirmation.",
                    usedFallbackSession = true
                ).also { AdbLogStore.logError(appContext, "Installer", "PackageInstaller.commit ($displayLabel)", it.message, exitCode = 124) }
            }

            if (result.success) {
                val doneStep = when {
                    result.awaitingUserConfirmation -> "Awaiting confirmation..."
                    isUpdate -> "Updated successfully."
                    else -> "Installed successfully."
                }
                onProgress(100, doneStep)
                onLog(result.message)
            } else {
                onLog("FAILED: ${result.message}")
            }
            result
        } catch (e: CancellationException) {
            waiters.remove(token)
            sessionMetas.remove(token)
            if (!committed && sessionId >= 0) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Android PackageInstaller session error", e)
            AdbLogStore.logError(appContext, "Installer", "PackageInstaller ($displayLabel)", e.message ?: e.javaClass.simpleName, exitCode = -1)
            waiters.remove(token)
            sessionMetas.remove(token)
            if (!committed && sessionId >= 0) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = e.message ?: "Unknown PackageInstaller error",
                usedFallbackSession = true
            )
        } finally {
            runCatching { session?.close() }
        }
    }

    private fun readCurrentSelfVersionLabel(context: Context): String? {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            formatVersionLabel(info.versionName, info.longVersionCode)
        }.getOrNull()
    }

    private fun formatVersionLabel(versionName: String?, versionCode: Long?): String? {
        val cleanName = versionName?.takeIf { it.isNotBlank() }
        return when {
            cleanName != null && versionCode != null -> "v$cleanName ($versionCode)"
            cleanName != null -> "v$cleanName"
            versionCode != null -> "build $versionCode"
            else -> null
        }
    }
}
