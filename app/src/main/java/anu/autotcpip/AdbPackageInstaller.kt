package anu.autotcpip

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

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
    val archiveFile: File? = null,
    val zipEntryName: String? = null,
    val isBaseCandidate: Boolean = false
)

data class StagedObbItem(
    val packageName: String,
    val fileName: String,
    val sizeBytes: Long,
    val archiveFile: File,
    val zipEntryName: String
)

data class PreparedPackageBundle(
    val workDir: File?,
    val displayTitle: String,
    val formatLabel: String,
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
        runCatching { workDir?.deleteRecursively() }
    }
}

data class InstallResult(
    val success: Boolean,
    val packageName: String?,
    val message: String
)

object AdbPackageInstaller {

    private const val TAG = "AdbPackageInstaller"
    private const val STREAM_RECYCLE_THRESHOLD = 5
    private const val BUFFER_SIZE = 32 * 1024
    const val PLAY_STORE_PACKAGE = "com.android.vending"

    private val SAFE_PKG_REGEX = Regex("""^[A-Za-z0-9._]+$""")
    private val SAFE_OBB_NAME_REGEX = Regex("""^[A-Za-z0-9._-]+\.obb$""", RegexOption.IGNORE_CASE)

    private val ABI_PATTERNS = listOf(
        Regex("""arm64[-_]?v8a""", RegexOption.IGNORE_CASE) to "arm64-v8a",
        Regex("""armeabi[-_]?v7a""", RegexOption.IGNORE_CASE) to "armeabi-v7a",
        Regex("""x86[-_]?64""", RegexOption.IGNORE_CASE) to "x86_64",
        Regex("""(?:^|[._-])x86(?:$|[._-])""", RegexOption.IGNORE_CASE) to "x86",
        Regex("""(?:^|[._-])armeabi(?:$|[._-])""", RegexOption.IGNORE_CASE) to "armeabi",
        Regex("""(?:^|[._-])riscv64(?:$|[._-])""", RegexOption.IGNORE_CASE) to "riscv64"
    )

    private val DPI_PATTERNS = listOf(
        Regex("""(?:^|[._-])ldpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 120,
        Regex("""(?:^|[._-])mdpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 160,
        Regex("""(?:^|[._-])tvdpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 213,
        Regex("""(?:^|[._-])hdpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 240,
        Regex("""(?:^|[._-])xhdpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 320,
        Regex("""(?:^|[._-])xxhdpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 480,
        Regex("""(?:^|[._-])xxxhdpi(?:$|[._-])""", RegexOption.IGNORE_CASE) to 640
    )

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

    suspend fun prepareFromUris(
        context: Context,
        uris: List<Uri>,
        onLog: (String) -> Unit
    ): PreparedPackageBundle = withContext(Dispatchers.IO) {
        require(uris.isNotEmpty()) { "No package file URI provided." }

        val appContext = context.applicationContext

        if (uris.size > 1) {
            return@withContext prepareMultipleApkUris(appContext, uris, onLog)
        }

        val uri = uris.first()
        val originalName = queryDisplayName(appContext, uri) ?: "package.apk"
        val mimeType = runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val isDirectApk = originalName.endsWith(".apk", ignoreCase = true) ||
            mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

        // Zero-copy fast path for plain .apk files when exact byte size is available
        if (isDirectApk) {
            val directSize = queryFileSize(appContext, uri)
            if (directSize > 0L) {
                onLog("Direct stream ready for $originalName (${formatBytes(directSize)}, no temp copy needed).")
                val directFile = if (uri.scheme.equals("file", ignoreCase = true)) {
                    uri.path?.let { File(it) }?.takeIf { it.canRead() }
                } else {
                    null
                }
                val apkMeta = directFile?.let { readPackageArchiveMetadata(appContext, it) }
                val singleItem = StagedApkItem(
                    splitName = "base.apk",
                    sourceLabel = originalName,
                    sizeBytes = directSize,
                    sourceUri = uri,
                    localFile = directFile,
                    isBaseCandidate = true
                )
                return@withContext PreparedPackageBundle(
                    workDir = null,
                    displayTitle = originalName,
                    formatLabel = "Single APK (direct stream)",
                    appLabel = apkMeta?.appLabel,
                    packageName = apkMeta?.packageName,
                    versionName = apkMeta?.versionName,
                    versionCode = apkMeta?.versionCode,
                    allApks = listOf(singleItem),
                    filteredApks = listOf(singleItem),
                    obbFiles = emptyList(),
                    skippedSplitsCount = 0
                )
            }
        }

        // Bundle archives (.apks, .xapk, .apkm, .aspk, .zip) or unknown-size streams need a seekable File for ZipFile
        val workDir = File(File(appContext.cacheDir, "installer_tmp"), UUID.randomUUID().toString())
        workDir.mkdirs()

        try {
            onLog("Staging $originalName for bundle/ZIP inspection...")
            val stagedFile = copyUriToFile(appContext, uri, File(workDir, sanitizeFileName(originalName)))
            if (stagedFile.length() <= 0L) {
                error("Selected file is empty.")
            }

            var isBundleArchive = false
            var hasRootAndroidManifest = false
            val rawApks = ArrayList<StagedApkItem>()
            val obbItems = ArrayList<StagedObbItem>()

            var jsonAppName: String? = null
            var jsonPackageName: String? = null
            var jsonVersionName: String? = null
            var jsonVersionCode: Long? = null
            val manifestExpansions = mutableMapOf<String, Pair<String, String>>()

            ZipFile(stagedFile).use { zip ->
                val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()

                entries.firstOrNull {
                    it.name.equals("manifest.json", ignoreCase = true) ||
                        it.name.endsWith("/manifest.json", ignoreCase = true)
                }?.let { manifestEntry ->
                    runCatching {
                        val txt = zip.getInputStream(manifestEntry).bufferedReader().use { it.readText() }
                        val obj = JSONObject(txt)
                        jsonAppName = obj.optString("name").takeIf { it.isNotBlank() }
                        jsonPackageName = obj.optString("package_name").takeIf { it.isNotBlank() }
                        jsonVersionName = obj.optString("version_name").takeIf { it.isNotBlank() }
                        jsonVersionCode = obj.optString("version_code").toLongOrNull()
                            ?: obj.optLong("version_code", -1L).takeIf { it > 0L }

                        val expansions = obj.optJSONArray("expansions")
                        if (expansions != null) {
                            for (i in 0 until expansions.length()) {
                                val exp = expansions.optJSONObject(i) ?: continue
                                val fileRel = exp.optString("file").trimStart('/')
                                val installPath = exp.optString("install_path").trimStart('/')
                                val obbMatch = Regex("""Android/obb/([^/]+)/([^/]+\.obb)$""", RegexOption.IGNORE_CASE)
                                    .find(installPath)
                                if (fileRel.isNotEmpty() && obbMatch != null) {
                                    manifestExpansions[fileRel.lowercase(Locale.ROOT)] =
                                        obbMatch.groupValues[1] to obbMatch.groupValues[2]
                                }
                            }
                        }
                    }
                }

                entries.firstOrNull {
                    it.name.equals("info.json", ignoreCase = true) ||
                        it.name.endsWith("/info.json", ignoreCase = true)
                }?.let { infoEntry ->
                    runCatching {
                        val txt = zip.getInputStream(infoEntry).bufferedReader().use { it.readText() }
                        val obj = JSONObject(txt)
                        if (jsonAppName == null) jsonAppName = obj.optString("app_name").takeIf { it.isNotBlank() }
                        if (jsonPackageName == null) jsonPackageName = obj.optString("pname").takeIf { it.isNotBlank() }
                        if (jsonVersionName == null) {
                            jsonVersionName = obj.optString("release_version").takeIf { it.isNotBlank() }
                        }
                    }
                }

                var splitIndex = 0
                for (entry in entries) {
                    val name = entry.name
                    if (name.startsWith("__MACOSX/") || name.contains("/._")) continue
                    if (name == "AndroidManifest.xml") {
                        hasRootAndroidManifest = true
                    }

                    if (name.endsWith(".apk", ignoreCase = true)) {
                        isBundleArchive = true
                        val baseName = name.substringAfterLast('/')
                        val exactSize = resolveZipEntrySize(zip, entry)
                        val lower = baseName.lowercase(Locale.ROOT)
                        val isBase = lower == "base.apk" ||
                            lower == "base-master.apk" ||
                            lower == "universal.apk" ||
                            (jsonPackageName != null && lower == "${jsonPackageName!!.lowercase(Locale.ROOT)}.apk")

                        val shortSplitName = if (isBase && splitIndex == 0) "base.apk" else "s${splitIndex}.apk"
                        splitIndex++

                        rawApks.add(
                            StagedApkItem(
                                splitName = shortSplitName,
                                sourceLabel = baseName,
                                sizeBytes = exactSize,
                                archiveFile = stagedFile,
                                zipEntryName = name,
                                isBaseCandidate = isBase
                            )
                        )
                    } else if (name.endsWith(".obb", ignoreCase = true)) {
                        val obbSize = resolveZipEntrySize(zip, entry)
                        val fromManifest = manifestExpansions[name.trimStart('/').lowercase(Locale.ROOT)]
                        val fromPath = Regex("""Android/obb/([^/]+)/([^/]+\.obb)$""", RegexOption.IGNORE_CASE)
                            .find(name)
                            ?.let { it.groupValues[1] to it.groupValues[2] }
                        val fallbackPkg = jsonPackageName?.let { pkg ->
                            pkg to name.substringAfterLast('/')
                        }
                        val target = fromManifest ?: fromPath ?: fallbackPkg
                        if (target != null &&
                            SAFE_PKG_REGEX.matches(target.first) &&
                            !target.first.contains("..") &&
                            SAFE_OBB_NAME_REGEX.matches(target.second)
                        ) {
                            obbItems.add(
                                StagedObbItem(
                                    packageName = target.first,
                                    fileName = target.second,
                                    sizeBytes = obbSize,
                                    archiveFile = stagedFile,
                                    zipEntryName = name
                                )
                            )
                        }
                    }
                }
            }

            if (!isBundleArchive) {
                if (!hasRootAndroidManifest) {
                    error("Archive does not contain any .apk files or an AndroidManifest.xml.")
                }
                val apkMeta = readPackageArchiveMetadata(appContext, stagedFile)
                val singleItem = StagedApkItem(
                    splitName = "base.apk",
                    sourceLabel = originalName,
                    sizeBytes = stagedFile.length(),
                    localFile = stagedFile,
                    isBaseCandidate = true
                )
                return@withContext PreparedPackageBundle(
                    workDir = workDir,
                    displayTitle = originalName,
                    formatLabel = "Single APK",
                    appLabel = apkMeta?.appLabel,
                    packageName = apkMeta?.packageName,
                    versionName = apkMeta?.versionName,
                    versionCode = apkMeta?.versionCode,
                    allApks = listOf(singleItem),
                    filteredApks = listOf(singleItem),
                    obbFiles = emptyList(),
                    skippedSplitsCount = 0
                )
            }

            if (rawApks.isEmpty()) {
                error("No .apk entries found inside $originalName.")
            }

            val sortedAll = rawApks.sortedWith(
                compareByDescending<StagedApkItem> { it.isBaseCandidate }
                    .thenBy { detectAbi(it.sourceLabel) != null || detectDpi(it.sourceLabel) != null }
                    .thenByDescending { it.sizeBytes }
            )
            val filtered = filterCompatibleSplits(appContext, sortedAll)

            var resolvedAppLabel = jsonAppName
            var resolvedPkg = jsonPackageName
            var resolvedVerName = jsonVersionName
            var resolvedVerCode = jsonVersionCode

            if (resolvedPkg == null) {
                val baseItem = filtered.firstOrNull() ?: sortedAll.first()
                val tmpBase = File(workDir, "_inspect_base.apk")
                if (baseItem.archiveFile != null && baseItem.zipEntryName != null) {
                    runCatching {
                        ZipFile(baseItem.archiveFile).use { zip ->
                            val entry = zip.getEntry(baseItem.zipEntryName)
                            if (entry != null) {
                                zip.getInputStream(entry).use { input ->
                                    FileOutputStream(tmpBase).use { output -> input.copyTo(output, BUFFER_SIZE) }
                                }
                            }
                        }
                        readPackageArchiveMetadata(appContext, tmpBase)?.let { meta ->
                            if (resolvedAppLabel == null) resolvedAppLabel = meta.appLabel
                            if (resolvedPkg == null) resolvedPkg = meta.packageName
                            if (resolvedVerName == null) resolvedVerName = meta.versionName
                            if (resolvedVerCode == null) resolvedVerCode = meta.versionCode
                        }
                    }
                    runCatching { tmpBase.delete() }
                }
            }

            val ext = originalName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            val formatLabel = when (ext) {
                "APKS", "XAPK", "APKM", "ASPK", "APKB", "ZIP" -> "$ext Bundle"
                else -> "Split APK Bundle"
            }

            PreparedPackageBundle(
                workDir = workDir,
                displayTitle = originalName,
                formatLabel = formatLabel,
                appLabel = resolvedAppLabel,
                packageName = resolvedPkg,
                versionName = resolvedVerName,
                versionCode = resolvedVerCode,
                allApks = sortedAll,
                filteredApks = filtered,
                obbFiles = obbItems,
                skippedSplitsCount = (sortedAll.size - filtered.size).coerceAtLeast(0)
            )
        } catch (e: Exception) {
            runCatching { workDir.deleteRecursively() }
            throw e
        }
    }

    private fun prepareMultipleApkUris(
        context: Context,
        uris: List<Uri>,
        onLog: (String) -> Unit
    ): PreparedPackageBundle {
        var workDir: File? = null
        val items = ArrayList<StagedApkItem>()

        try {
            for ((index, uri) in uris.withIndex()) {
                val name = queryDisplayName(context, uri) ?: "split_$index.apk"
                val lower = name.lowercase(Locale.ROOT)
                val isBase = lower == "base.apk" || lower.contains("base-master")
                val shortSplitName = if (isBase) "base_$index.apk" else "s$index.apk"

                val directSize = queryFileSize(context, uri)
                if (directSize > 0L) {
                    onLog("Direct stream ready for $name (${index + 1}/${uris.size}, ${formatBytes(directSize)}).")
                    items.add(
                        StagedApkItem(
                            splitName = shortSplitName,
                            sourceLabel = name,
                            sizeBytes = directSize,
                            sourceUri = uri,
                            isBaseCandidate = isBase
                        )
                    )
                } else {
                    if (workDir == null) {
                        workDir = File(File(context.cacheDir, "installer_tmp"), UUID.randomUUID().toString())
                        workDir.mkdirs()
                    }
                    onLog("Staging $name (${index + 1}/${uris.size}, unknown size)...")
                    val safeFile = File(workDir, "${index}_${sanitizeFileName(name)}")
                    copyUriToFile(context, uri, safeFile)
                    if (safeFile.length() <= 0L) continue
                    items.add(
                        StagedApkItem(
                            splitName = shortSplitName,
                            sourceLabel = name,
                            sizeBytes = safeFile.length(),
                            localFile = safeFile,
                            isBaseCandidate = isBase
                        )
                    )
                }
            }

            if (items.isEmpty()) {
                error("None of the selected files could be read.")
            }

            val sorted = items.sortedWith(
                compareByDescending<StagedApkItem> { it.isBaseCandidate }
                    .thenByDescending { it.sizeBytes }
            )
            val meta = sorted.firstNotNullOfOrNull { item ->
                item.localFile?.let { readPackageArchiveMetadata(context, it) }
            }

            return PreparedPackageBundle(
                workDir = workDir,
                displayTitle = "${sorted.size} selected APK files",
                formatLabel = "Multi-APK Selection",
                appLabel = meta?.appLabel,
                packageName = meta?.packageName,
                versionName = meta?.versionName,
                versionCode = meta?.versionCode,
                allApks = sorted,
                filteredApks = sorted,
                obbFiles = emptyList(),
                skippedSplitsCount = 0
            )
        } catch (e: Exception) {
            runCatching { workDir?.deleteRecursively() }
            throw e
        }
    }

    suspend fun installBundle(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit
    ): InstallResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val apksToInstall = if (options.installAllSplits) bundle.allApks else bundle.filteredApks
        if (apksToInstall.isEmpty()) {
            return@withContext InstallResult(false, bundle.packageName, "No APK files selected for installation.")
        }

        val totalBytes = apksToInstall.sumOf { it.sizeBytes } + bundle.obbFiles.sumOf { it.sizeBytes }
        var streamedSoFar = 0L

        onProgress(2, "Connecting to local ADB...")
        val manager = AdbConnectionManager.getInstance(appContext)
        var endpoint = ensureAdbReadyForInstall(appContext, manager, onLog)
            ?: return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "Could not connect to local ADB (port 5555 or Wireless Debugging). Open the app and enable tcpip 5555 first."
            )

        var streamsUsedOnConn = 0
        var sessionId: String? = null

        suspend fun ensureFreshConnection() {
            coroutineContext.ensureActive()
            if (streamsUsedOnConn >= STREAM_RECYCLE_THRESHOLD || !manager.isConnected()) {
                runCatching { manager.disconnect() }
                val ok = connectToEndpoint(appContext, manager, endpoint)
                if (!ok) {
                    error("Lost local ADB connection to ${endpoint.describe()}.")
                }
                streamsUsedOnConn = 0
            }
        }

        return@withContext try {
            // 1. Create PackageInstaller session
            onProgress(5, "Creating install session...")
            val createCmd = buildInstallCreateCommand(options, apksToInstall.sumOf { it.sizeBytes })
            onLog("> $createCmd")
            ensureFreshConnection()
            var createOutput = runExecCommand(manager, createCmd)
            streamsUsedOnConn++

            // If 127.0.0.1:5555 returned an empty response (e.g. stale/unready socket), retry via mDNS Wireless ADB
            if (createOutput.isEmpty() && endpoint is AdbEndpoint.Tcp) {
                onLog("Empty response on ${endpoint.describe()}; retrying via Wireless ADB (mDNS)...")
                runCatching { manager.disconnect() }
                if (connectToEndpoint(appContext, manager, AdbEndpoint.AutoMdns)) {
                    endpoint = AdbEndpoint.AutoMdns
                    streamsUsedOnConn = 0
                    createOutput = runExecCommand(manager, createCmd)
                    streamsUsedOnConn++
                }
            }

            onLog(createOutput.ifEmpty { "(no output)" })

            val match = Regex("""\[(\d+)]""").find(createOutput)
            sessionId = match?.groupValues?.getOrNull(1)
            if (sessionId.isNullOrEmpty() || !createOutput.contains("Success", ignoreCase = true)) {
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = "Failed to create install session: ${createOutput.ifEmpty { "empty response" }}"
                )
            }

            // 2. Stream each APK split using raw binary exec: pipe
            val zipCache = HashMap<File, ZipFile>()
            try {
                for ((idx, item) in apksToInstall.withIndex()) {
                    ensureFreshConnection()
                    val label = "${item.sourceLabel} (${formatBytes(item.sizeBytes)})"
                    onLog("Streaming [${idx + 1}/${apksToInstall.size}] $label...")

                    val writeCmd = "pm install-write -S ${item.sizeBytes} $sessionId ${item.splitName} -"
                    val inputProvider: () -> InputStream = {
                        when {
                            item.localFile != null -> FileInputStream(item.localFile)
                            item.sourceUri != null -> {
                                appContext.contentResolver.openInputStream(item.sourceUri)
                                    ?: error("Unable to open stream for ${item.sourceLabel}")
                            }
                            item.archiveFile != null && item.zipEntryName != null -> {
                                val zf = zipCache.getOrPut(item.archiveFile) { ZipFile(item.archiveFile) }
                                val entry = zf.getEntry(item.zipEntryName)
                                    ?: error("Missing ZIP entry: ${item.zipEntryName}")
                                zf.getInputStream(entry)
                            }
                            else -> error("Invalid APK source for ${item.sourceLabel}")
                        }
                    }

                    val writeResponse = streamInputToExecCommand(
                        manager = manager,
                        command = writeCmd,
                        expectedSize = item.sizeBytes,
                        inputStream = inputProvider()
                    ) { delta ->
                        streamedSoFar += delta
                        val pct = if (totalBytes > 0L) {
                            (5 + ((streamedSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                        } else {
                            50
                        }
                        onProgress(pct, "Streaming ${item.sourceLabel} ($pct%)...")
                    }
                    streamsUsedOnConn++
                    onLog(writeResponse.ifEmpty { "(no output)" })

                    if (!writeResponse.contains("Success", ignoreCase = true)) {
                        abandonSessionQuietly(manager, sessionId)
                        return@withContext InstallResult(
                            success = false,
                            packageName = bundle.packageName,
                            message = "Failed streaming ${item.sourceLabel}: ${writeResponse.ifEmpty { "empty response" }}"
                        )
                    }
                }

                // 3. Copy OBB expansion files (if present in XAPK/ZIP bundle)
                for ((idx, obb) in bundle.obbFiles.withIndex()) {
                    ensureFreshConnection()
                    onLog("Copying OBB [${idx + 1}/${bundle.obbFiles.size}] ${obb.fileName} (${formatBytes(obb.sizeBytes)})...")
                    val zf = zipCache.getOrPut(obb.archiveFile) { ZipFile(obb.archiveFile) }
                    val entry = zf.getEntry(obb.zipEntryName)
                        ?: error("Missing OBB entry: ${obb.zipEntryName}")
                    val dirPath = "/sdcard/Android/obb/${obb.packageName}"
                    val destPath = "$dirPath/${obb.fileName}"
                    runExecCommand(manager, "mkdir -p $dirPath")
                    streamsUsedOnConn++
                    ensureFreshConnection()
                    val obbCmd = "sh -c 'head -c ${obb.sizeBytes} > $destPath && echo OK'"
                    val obbResponse = streamInputToExecCommand(
                        manager = manager,
                        command = obbCmd,
                        expectedSize = obb.sizeBytes,
                        inputStream = zf.getInputStream(entry)
                    ) { delta ->
                        streamedSoFar += delta
                        val pct = if (totalBytes > 0L) {
                            (5 + ((streamedSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                        } else {
                            88
                        }
                        onProgress(pct, "Copying OBB ${obb.fileName} ($pct%)...")
                    }
                    streamsUsedOnConn++
                    onLog("OBB result: ${obbResponse.ifEmpty { "(no output)" }}")
                }
            } finally {
                zipCache.values.forEach { runCatching { it.close() } }
            }

            // 4. Commit install session
            onProgress(94, "Committing installation...")
            ensureFreshConnection()
            val commitCmd = "pm install-commit $sessionId"
            onLog("> $commitCmd")
            val commitOutput = runExecCommand(manager, commitCmd)
            streamsUsedOnConn++
            onLog(commitOutput.ifEmpty { "(no output)" })

            if (commitOutput.contains("Success", ignoreCase = true)) {
                onProgress(100, "Installed successfully.")
                InstallResult(
                    success = true,
                    packageName = bundle.packageName,
                    message = if (options.setPlayStoreInstaller) {
                        "Installed successfully (installer: $PLAY_STORE_PACKAGE)."
                    } else {
                        "Installed successfully."
                    }
                )
            } else {
                abandonSessionQuietly(manager, sessionId)
                InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = commitOutput.ifEmpty { "Installation failed (empty response)." }
                )
            }
        } catch (e: CancellationException) {
            sessionId?.let { abandonSessionQuietly(manager, it) }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Install error", e)
            sessionId?.let { abandonSessionQuietly(manager, it) }
            InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = e.message ?: "Unknown installation error"
            )
        } finally {
            runCatching { manager.disconnect() }
        }
    }

    private sealed class AdbEndpoint {
        data class Tcp(val host: String, val port: Int) : AdbEndpoint()
        data object AutoMdns : AdbEndpoint()

        fun describe(): String = when (this) {
            is Tcp -> "$host:$port"
            AutoMdns -> "Wireless ADB (mDNS)"
        }
    }

    private suspend fun connectToEndpoint(
        context: Context,
        manager: AbsAdbConnectionManager,
        endpoint: AdbEndpoint
    ): Boolean {
        runCatching { manager.disconnect() }
        return when (endpoint) {
            is AdbEndpoint.Tcp -> {
                runCatching { manager.connect(endpoint.host, endpoint.port) }.getOrDefault(false) ||
                    manager.isConnected()
            }
            AdbEndpoint.AutoMdns -> {
                runCatching { manager.autoConnect(context, 10_000L) }.getOrDefault(false) ||
                    manager.isConnected()
            }
        }
    }

    private suspend fun ensureAdbReadyForInstall(
        context: Context,
        manager: AbsAdbConnectionManager,
        onLog: (String) -> Unit
    ): AdbEndpoint? {
        if (AdbConnectionManager.isTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT)) {
            onLog("Port 5555 is open; connecting to 127.0.0.1:5555...")
            val tcp = AdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
            if (connectToEndpoint(context, manager, tcp)) {
                AdbConnectionManager.ensureAdbEnabled(context, manager)
                return tcp
            }
        }

        if (AdbConnectionManager.hasWriteSecureSettings(context)) {
            val wirelessOn = runCatching {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
            }.getOrDefault(false)
            if (!wirelessOn) {
                onLog("Port 5555 is closed; enabling Wireless Debugging...")
                runCatching {
                    Settings.Global.putLong(context.contentResolver, "adb_allowed_connection_time", 0L)
                    Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                }
                delay(3_500L)
            }
        }

        onLog("Connecting to Wireless Debugging via mDNS...")
        if (connectToEndpoint(context, manager, AdbEndpoint.AutoMdns)) {
            onLog("Connected via Wireless Debugging. Opening TCP port 5555...")
            runCatching {
                manager.openStream("tcpip:${AdbConnectionManager.DEFAULT_TCPIP_PORT}").use { stream ->
                    AdbConnectionManager.readStreamText(stream)
                }
            }
            runCatching { manager.disconnect() }

            if (AdbConnectionManager.waitForTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT, 8_000L)) {
                AdbConnectionManager.ensureAdbEnabled(context)
                val tcp = AdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
                if (connectToEndpoint(context, manager, tcp)) {
                    onLog("Connected to 127.0.0.1:5555 (adb_enabled verified).")
                    return tcp
                }
            }

            if (connectToEndpoint(context, manager, AdbEndpoint.AutoMdns)) {
                return AdbEndpoint.AutoMdns
            }
        }

        return null
    }

    private fun buildInstallCreateCommand(options: InstallOptions, totalApkBytes: Long): String {
        val args = ArrayList<String>()
        args.add("pm install-create")
        args.add("-r")
        if (options.setPlayStoreInstaller) {
            args.add("-i")
            args.add(PLAY_STORE_PACKAGE)
        }
        if (options.allowDowngrade) args.add("-d")
        if (options.allowTestOnly) args.add("-t")
        if (options.grantRuntimePermissions) args.add("-g")
        if (options.bypassLowTargetSdk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            args.add("--bypass-low-target-sdk-block")
        }
        if (totalApkBytes > 0L) {
            args.add("-S")
            args.add(totalApkBytes.toString())
        }
        return args.joinToString(" ")
    }

    private fun runExecCommand(manager: AbsAdbConnectionManager, command: String): String {
        return manager.openStream("exec:$command").use { stream ->
            AdbConnectionManager.readStreamText(stream)
        }
    }

    private suspend fun streamInputToExecCommand(
        manager: AbsAdbConnectionManager,
        command: String,
        expectedSize: Long,
        inputStream: InputStream,
        onBytesWritten: (Int) -> Unit
    ): String {
        return manager.openStream("exec:$command").use { stream ->
            val out = stream.openOutputStream()
            val buf = ByteArray(BUFFER_SIZE)
            var remaining = expectedSize
            inputStream.use { input ->
                while (remaining > 0L) {
                    coroutineContext.ensureActive()
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val read = input.read(buf, 0, toRead)
                    if (read < 0) break
                    out.write(buf, 0, read)
                    remaining -= read
                    onBytesWritten(read)
                }
            }
            out.flush()
            if (remaining > 0L) {
                error("Unexpected EOF while streaming ($remaining bytes short).")
            }
            AdbConnectionManager.readStreamText(stream)
        }
    }

    private fun abandonSessionQuietly(manager: AbsAdbConnectionManager, sessionId: String) {
        runCatching {
            if (manager.isConnected()) {
                runExecCommand(manager, "pm install-abandon $sessionId")
            }
        }
    }

    private fun filterCompatibleSplits(
        context: Context,
        allApks: List<StagedApkItem>
    ): List<StagedApkItem> {
        if (allApks.size <= 1) return allApks

        val abiByItem = allApks.associateWith { detectAbi(it.sourceLabel) }
        val presentAbis = abiByItem.values.filterNotNull().distinct()
        val chosenAbi = if (presentAbis.size >= 2) {
            Build.SUPPORTED_ABIS.firstOrNull { supported ->
                presentAbis.any { it.equals(supported, ignoreCase = true) }
            }
        } else {
            null
        }

        val dpiByItem = allApks.associateWith { detectDpi(it.sourceLabel) }
        val presentDpis = dpiByItem.values.filterNotNull().distinct()
        val deviceDpi = context.resources.displayMetrics.densityDpi
        val chosenDpi = if (presentDpis.size >= 2) {
            presentDpis.minWithOrNull(
                compareBy<Int> { kotlin.math.abs(it - deviceDpi) }
                    .thenBy { if (it >= deviceDpi) 0 else 1 }
            )
        } else {
            null
        }

        val filtered = allApks.filter { item ->
            val itemAbi = abiByItem[item]
            val abiOk = chosenAbi == null || itemAbi == null || itemAbi.equals(chosenAbi, ignoreCase = true)
            val itemDpi = dpiByItem[item]
            val dpiOk = chosenDpi == null || itemDpi == null || itemDpi == chosenDpi
            abiOk && dpiOk
        }

        return filtered.ifEmpty { allApks }
    }

    private fun detectAbi(fileName: String): String? {
        for ((pattern, abi) in ABI_PATTERNS) {
            if (pattern.containsMatchIn(fileName)) return abi
        }
        return null
    }

    private fun detectDpi(fileName: String): Int? {
        for ((pattern, dpi) in DPI_PATTERNS) {
            if (pattern.containsMatchIn(fileName)) return dpi
        }
        return null
    }

    private data class ArchiveMetadata(
        val appLabel: String?,
        val packageName: String?,
        val versionName: String?,
        val versionCode: Long?
    )

    private fun readPackageArchiveMetadata(context: Context, apkFile: File): ArchiveMetadata? {
        return runCatching {
            val pm = context.packageManager
            val info: PackageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            } ?: return@runCatching null

            val appInfo = info.applicationInfo?.apply {
                sourceDir = apkFile.absolutePath
                publicSourceDir = apkFile.absolutePath
            }
            val label = appInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
            ArchiveMetadata(
                appLabel = label,
                packageName = info.packageName,
                versionName = info.versionName,
                versionCode = info.longVersionCode
            )
        }.getOrNull()
    }

    private fun resolveZipEntrySize(zip: ZipFile, entry: java.util.zip.ZipEntry): Long {
        if (entry.size >= 0L) return entry.size
        var count = 0L
        val buf = ByteArray(BUFFER_SIZE)
        zip.getInputStream(entry).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                count += n
            }
        }
        return count
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File): File {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Unable to open selected file URI.")
        input.use { src ->
            FileOutputStream(dest).use { dst ->
                src.copyTo(dst, BUFFER_SIZE)
            }
        }
        return dest
    }

    private fun queryFileSize(context: Context, uri: Uri): Long {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val len = uri.path?.let { File(it).length() } ?: -1L
            if (len > 0L) return len
        }
        if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !cursor.isNull(idx)) {
                            val size = cursor.getLong(idx)
                            if (size > 0L) return size
                        }
                    }
                }
            }
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) return afd.length
                }
            }
        }
        return -1L
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            cursor.getString(idx)?.takeIf { it.isNotBlank() }?.let { return it }
                        }
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun sanitizeFileName(raw: String): String {
        val clean = raw.substringAfterLast('/').replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        return clean.ifBlank { "package.apk" }
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}
