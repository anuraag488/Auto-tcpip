package anu.autotcpip

import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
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
    val zipEntry: ZipEntryMeta? = null,
    val isBaseCandidate: Boolean = false
)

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

    private const val TAG = "AdbPackageInstaller"
    private const val BUFFER_SIZE = 32 * 1024
    private const val WRITE_CHUNK_SIZE = 16 * 1024
    private const val CONNECT_TIMEOUT_MS = 12_000L
    private const val STEP_TIMEOUT_MS = 30_000L
    private const val STREAM_INACTIVITY_TIMEOUT_MS = 45_000L
    private const val COMMIT_TIMEOUT_MS = 120_000L
    private const val MAX_LINE_BYTES = 64 * 1024
    private const val CHANNEL_LINE_CAPACITY = 512
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    const val PLAY_STORE_PACKAGE = "com.android.vending"

    private val SAFE_PKG_REGEX = Regex("""^[A-Za-z0-9._]+$""")
    private val SAFE_OBB_NAME_REGEX = Regex("""^[A-Za-z0-9._-]+\.obb$""", RegexOption.IGNORE_CASE)
    private val BASE_MASTER_INDEXED_REGEX = Regex("""base-master_\d+\.apk""")
    private val OBB_PATH_REGEX = Regex("""Android/obb/([^/]+)/([^/]+\.obb)$""", RegexOption.IGNORE_CASE)
    private val SESSION_ID_REGEX = Regex("""\[(\d+)]""")
    private val MASTER_VARIANT_REGEX = Regex("""^base-master(?:_(\d+))?\.apk$""", RegexOption.IGNORE_CASE)
    private val VARIANT_SUFFIX_REGEX = Regex("""^(.+?)(?:_(\d+))?\.apk$""", RegexOption.IGNORE_CASE)
    private val UNSAFE_FILENAME_REGEX = Regex("""[^A-Za-z0-9._-]""")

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

    private val KNOWN_LANG_CODES: Set<String> = (
        Locale.getISOLanguages().map { it.lowercase(Locale.ROOT) } +
            listOf("in", "iw", "ji", "fil", "tl", "he", "id", "yi", "zh")
        ).toSet()

    private val LANG_SPLIT_PATTERNS = listOf(
        Regex("""(?:^|[._-])(?:split_)?config[._-](?:b\+([a-z]{2,3})(?:\+[A-Za-z0-9]+)*|([a-z]{2,3})(?:[-_]r?[A-Z]{2})?)\.apk$"""),
        Regex("""^base-([a-z]{2,3})(?:[-_]r?[A-Z]{2})?(?:_\d+)?\.apk$""")
    )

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
                "v$oldName \u2192 v$cleanNewName"
            oldName != null && cleanNewName != null && newVersionCode != null && oldCode != newVersionCode ->
                "v$cleanNewName ($oldCode \u2192 $newVersionCode)"
            cleanNewName != null ->
                "v$cleanNewName"
            oldName != null && newVersionCode != null && oldCode != newVersionCode ->
                "v$oldName ($oldCode \u2192 $newVersionCode)"
            newVersionCode != null && oldCode != newVersionCode ->
                "build $oldCode \u2192 $newVersionCode"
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
    ): String? = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext null
        val appContext = context.applicationContext

        if (uris.size > 1) {
            val candidate = uris.firstOrNull { uri ->
                val n = queryDisplayName(appContext, uri)?.lowercase(Locale.ROOT).orEmpty()
                n == "base.apk" || n.contains("base-master")
            } ?: uris.first()
            val resolved = resolveReadableFileFromUri(appContext, candidate)
            return@withContext readSingleApkMetadataZeroCopy(appContext, candidate, resolved)?.packageName
        }

        val uri = uris.first()
        val originalName = queryDisplayName(appContext, uri) ?: "package.apk"
        val mimeType = runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val resolvedFile = resolveReadableFileFromUri(appContext, uri)
        val isDirectApk = originalName.endsWith(".apk", ignoreCase = true) ||
            mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

        if (isDirectApk) {
            return@withContext readSingleApkMetadataZeroCopy(appContext, uri, resolvedFile)?.packageName
        }

        var archive: ZipArchiveSource? = null
        try {
            if (resolvedFile != null) {
                archive = runCatching { FileZipSource(resolvedFile, "peek") }.getOrNull()
            }
            if (archive == null) {
                val pfd = runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    archive = runCatching { ChannelZipSource(pfd, "peek") }
                        .onFailure { runCatching { pfd.close() } }
                        .getOrNull()
                }
            }

            // Fallback for non-seekable content:// streams (e.g. cloud/pipe providers)
            if (archive == null) {
                return@withContext peekPackageNameViaZipStream(appContext, uri)
            }

            val openArchive = archive
            val fileEntries = openArchive.entries.filter { !it.isDirectory }

            // 1. bundletool toc.pb
            fileEntries.firstOrNull {
                it.name.equals("toc.pb", ignoreCase = true) || it.name.endsWith("/toc.pb", ignoreCase = true)
            }?.let { tocEntry ->
                val pkg = runCatching {
                    val bytes = openArchive.openEntry(tocEntry).use { readBoundedBytes(it, 8 * 1024 * 1024) }
                    BundleToolTocParser.parse(bytes)?.packageName
                }.getOrNull()
                if (!pkg.isNullOrBlank()) return@withContext pkg
            }

            // 2. XAPK manifest.json
            fileEntries.firstOrNull {
                it.name.equals("manifest.json", ignoreCase = true) || it.name.endsWith("/manifest.json", ignoreCase = true)
            }?.let { entry ->
                val pkg = runCatching {
                    val txt = openArchive.openEntry(entry).bufferedReader().use { it.readText() }
                    JSONObject(txt).optString("package_name").takeIf { it.isNotBlank() }
                }.getOrNull()
                if (!pkg.isNullOrBlank()) return@withContext pkg
            }

            // 3. APKM info.json
            fileEntries.firstOrNull {
                it.name.equals("info.json", ignoreCase = true) || it.name.endsWith("/info.json", ignoreCase = true)
            }?.let { entry ->
                val pkg = runCatching {
                    val txt = openArchive.openEntry(entry).bufferedReader().use { it.readText() }
                    JSONObject(txt).optString("pname").takeIf { it.isNotBlank() }
                }.getOrNull()
                if (!pkg.isNullOrBlank()) return@withContext pkg
            }

            // 4. Renamed single APK (root AndroidManifest.xml)
            readManifestFromZipArchive(openArchive)?.packageName?.takeIf { it.isNotBlank() }?.let {
                return@withContext it
            }

            // 5. Fallback: base/master APK inside bundle
            val apkEntries = fileEntries.filter {
                !it.name.startsWith("__MACOSX/") && !it.name.contains("/._") && it.name.endsWith(".apk", ignoreCase = true)
            }
            val baseEntry = apkEntries.firstOrNull { entry ->
                val lower = entry.name.substringAfterLast('/').lowercase(Locale.ROOT)
                lower == "base.apk" || lower == "base-master.apk" ||
                    BASE_MASTER_INDEXED_REGEX.matches(lower) || lower == "universal.apk"
            } ?: apkEntries.maxByOrNull { it.uncompressedSize }

            if (baseEntry != null) {
                return@withContext runCatching {
                    openArchive.openEntry(baseEntry).use { readManifestFromApkStream(it)?.packageName }
                }.getOrNull()
            }
            null
        } finally {
            runCatching { archive?.close() }
        }
    }

    private fun peekPackageNameViaZipStream(context: Context, uri: Uri): String? {
        return runCatching {
            val input = context.contentResolver.openInputStream(uri) ?: return@runCatching null
            ZipInputStream(input).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name
                    when {
                        name == "AndroidManifest.xml" -> {
                            val bytes = readBoundedBytes(zis, 2 * 1024 * 1024)
                            AxmlManifestParser.parse(bytes)?.packageName?.takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                        name.equals("toc.pb", ignoreCase = true) || name.endsWith("/toc.pb", ignoreCase = true) -> {
                            val bytes = readBoundedBytes(zis, 8 * 1024 * 1024)
                            BundleToolTocParser.parse(bytes)?.packageName?.takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                        name.equals("manifest.json", ignoreCase = true) || name.endsWith("/manifest.json", ignoreCase = true) -> {
                            val txt = String(readBoundedBytes(zis, 512 * 1024), Charsets.UTF_8)
                            JSONObject(txt).optString("package_name").takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                        name.equals("info.json", ignoreCase = true) || name.endsWith("/info.json", ignoreCase = true) -> {
                            val txt = String(readBoundedBytes(zis, 512 * 1024), Charsets.UTF_8)
                            JSONObject(txt).optString("pname").takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                    }
                }
                null
            }
        }.getOrNull()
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
        val resolvedFile = resolveReadableFileFromUri(appContext, uri)

        val isDirectApk = originalName.endsWith(".apk", ignoreCase = true) ||
            mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

        if (isDirectApk) {
            val directSize = resolvedFile?.length()?.takeIf { it > 0L } ?: queryFileSize(appContext, uri)
            if (directSize > 0L) {
                val accessNote = if (resolvedFile != null) {
                    "direct path ${resolvedFile.absolutePath}"
                } else {
                    "direct content URI stream"
                }
                onLog("Zero-copy ready for $originalName (${formatBytes(directSize)}, $accessNote).")

                val apkMeta = readSingleApkMetadataZeroCopy(appContext, uri, resolvedFile)
                val resolvedLabel = apkMeta?.appLabel
                    ?: resolveInstalledAppLabel(appContext, apkMeta?.packageName)
                val singleItem = StagedApkItem(
                    splitName = "base.apk",
                    sourceLabel = originalName,
                    sizeBytes = directSize,
                    sourceUri = uri,
                    localFile = resolvedFile,
                    isBaseCandidate = true
                )
                return@withContext PreparedPackageBundle(
                    workDir = null,
                    zipArchive = null,
                    displayTitle = originalName,
                    formatLabel = "Single APK (zero-copy)",
                    variantSummary = null,
                    appLabel = resolvedLabel,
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

        var workDir: File? = null
        var archive: ZipArchiveSource? = null
        var stagedFileForSingleApk: File? = resolvedFile

        try {
            if (resolvedFile != null) {
                archive = runCatching {
                    FileZipSource(resolvedFile, "direct file ${resolvedFile.absolutePath}")
                }.getOrNull()
            }

            if (archive == null) {
                val pfd = runCatching { appContext.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
                if (pfd != null) {
                    archive = runCatching {
                        ChannelZipSource(pfd, "zero-copy file descriptor")
                    }.onFailure {
                        runCatching { pfd.close() }
                    }.getOrNull()
                }
            }

            if (archive == null) {
                onLog("URI is not directly seekable; staging $originalName to temp cache...")
                workDir = File(File(appContext.cacheDir, "installer_tmp"), UUID.randomUUID().toString())
                workDir.mkdirs()
                val staged = copyUriToFile(appContext, uri, File(workDir, sanitizeFileName(originalName)))
                if (staged.length() <= 0L) error("Selected file is empty.")
                stagedFileForSingleApk = staged
                archive = FileZipSource(staged, "staged cache copy")
            } else {
                onLog("Opened $originalName without copying (${archive.modeDescription}).")
            }

            val openArchive = requireNotNull(archive)
            val fileEntries = openArchive.entries.filter { !it.isDirectory }

            // 1. Check for bundletool toc.pb first (handles multi-variant APK sets cleanly)
            val tocEntry = fileEntries.firstOrNull {
                it.name.equals("toc.pb", ignoreCase = true) ||
                    it.name.endsWith("/toc.pb", ignoreCase = true)
            }
            if (tocEntry != null) {
                val tocBytes = runCatching {
                    openArchive.openEntry(tocEntry).use { readBoundedBytes(it, 8 * 1024 * 1024) }
                }.getOrNull()
                val parsedToc = tocBytes?.let { BundleToolTocParser.parse(it) }
                val tocSelection = parsedToc?.let { BundleToolTocParser.selectForDevice(appContext, it) }

                if (tocSelection != null) {
                    val entriesByPath = fileEntries.associateBy { it.name.trimStart('/') }
                    val entriesByPathLower = fileEntries.associateBy { it.name.trimStart('/').lowercase(Locale.ROOT) }

                    fun mapSelectedList(list: List<TocSelectedApk>): List<StagedApkItem> {
                        val out = ArrayList<StagedApkItem>(list.size)
                        var idx = 0
                        for (sel in list) {
                            val norm = sel.path.trimStart('/')
                            val ze = entriesByPath[norm]
                                ?: entriesByPathLower[norm.lowercase(Locale.ROOT)]
                                ?: continue
                            val baseName = norm.substringAfterLast('/')
                            val size = resolveEntrySize(openArchive, ze)
                            val shortSplit = if (sel.isMasterSplit && idx == 0) "base.apk" else "s${idx}.apk"
                            idx++
                            out.add(
                                StagedApkItem(
                                    splitName = shortSplit,
                                    sourceLabel = baseName,
                                    sizeBytes = size,
                                    zipEntry = ze,
                                    isBaseCandidate = sel.isMasterSplit
                                )
                            )
                        }
                        return out
                    }

                    val allVariantItems = mapSelectedList(tocSelection.allVariantApks)
                    val filteredVariantItems = mapSelectedList(tocSelection.filteredVariantApks)
                        .ifEmpty { allVariantItems }

                    if (filteredVariantItems.isNotEmpty()) {
                        onLog(
                            "Parsed bundletool toc.pb: selected variant ${tocSelection.variantSummary} " +
                                "(${filteredVariantItems.size}/${allVariantItems.size} splits matched device)."
                        )

                        var resolvedPkg = tocSelection.packageName
                        var resolvedVerName: String? = null
                        var resolvedVerCode: Long? = null

                        val masterEntry = filteredVariantItems.first().zipEntry
                        if (masterEntry != null) {
                            runCatching {
                                openArchive.openEntry(masterEntry).use { apkStream ->
                                    readManifestFromApkStream(apkStream)?.let { parsed ->
                                        if (resolvedPkg == null) resolvedPkg = parsed.packageName
                                        resolvedVerName = parsed.versionName
                                        resolvedVerCode = parsed.versionCode
                                    }
                                }
                            }
                        }

                        val resolvedAppLabel = resolveInstalledAppLabel(appContext, resolvedPkg)

                        val ext = originalName.substringAfterLast('.', "").uppercase(Locale.ROOT)
                        val fmtPrefix = if (ext == "APKS" || ext == "ZIP") "$ext Bundle" else "APK Set"
                        val formatLabel = if (workDir == null) {
                            "$fmtPrefix (toc.pb, zero-copy)"
                        } else {
                            "$fmtPrefix (toc.pb)"
                        }

                        return@withContext PreparedPackageBundle(
                            workDir = workDir,
                            zipArchive = openArchive,
                            displayTitle = originalName,
                            formatLabel = formatLabel,
                            variantSummary = tocSelection.variantSummary,
                            appLabel = resolvedAppLabel,
                            packageName = resolvedPkg,
                            versionName = resolvedVerName,
                            versionCode = resolvedVerCode,
                            allApks = allVariantItems,
                            filteredApks = filteredVariantItems,
                            obbFiles = emptyList(),
                            skippedSplitsCount = (allVariantItems.size - filteredVariantItems.size).coerceAtLeast(0)
                        )
                    }
                }
            }

            // 2. Standard bundle pipeline (XAPK / APKM / SAI APKS / generic ZIP)
            var isBundleArchive = false
            var hasRootAndroidManifest = false
            val rawApks = ArrayList<StagedApkItem>()
            val obbItems = ArrayList<StagedObbItem>()

            var jsonAppName: String? = null
            var jsonPackageName: String? = null
            var jsonVersionName: String? = null
            var jsonVersionCode: Long? = null
            val manifestExpansions = mutableMapOf<String, Pair<String, String>>()

            fileEntries.firstOrNull {
                it.name.equals("manifest.json", ignoreCase = true) ||
                    it.name.endsWith("/manifest.json", ignoreCase = true)
            }?.let { manifestEntry ->
                runCatching {
                    val txt = openArchive.openEntry(manifestEntry).bufferedReader().use { it.readText() }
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
                            val obbMatch = OBB_PATH_REGEX.find(installPath)
                            if (fileRel.isNotEmpty() && obbMatch != null) {
                                manifestExpansions[fileRel.lowercase(Locale.ROOT)] =
                                    obbMatch.groupValues[1] to obbMatch.groupValues[2]
                            }
                        }
                    }
                }
            }

            fileEntries.firstOrNull {
                it.name.equals("info.json", ignoreCase = true) ||
                    it.name.endsWith("/info.json", ignoreCase = true)
            }?.let { infoEntry ->
                runCatching {
                    val txt = openArchive.openEntry(infoEntry).bufferedReader().use { it.readText() }
                    val obj = JSONObject(txt)
                    if (jsonAppName == null) jsonAppName = obj.optString("app_name").takeIf { it.isNotBlank() }
                    if (jsonPackageName == null) jsonPackageName = obj.optString("pname").takeIf { it.isNotBlank() }
                    if (jsonVersionName == null) {
                        jsonVersionName = obj.optString("release_version").takeIf { it.isNotBlank() }
                    }
                }
            }

            var splitIndex = 0
            for (entry in fileEntries) {
                val name = entry.name
                if (name.startsWith("__MACOSX/") || name.contains("/._")) continue
                if (name == "AndroidManifest.xml") {
                    hasRootAndroidManifest = true
                }

                if (name.endsWith(".apk", ignoreCase = true)) {
                    isBundleArchive = true
                    val baseName = name.substringAfterLast('/')
                    val exactSize = resolveEntrySize(openArchive, entry)
                    val lower = baseName.lowercase(Locale.ROOT)
                    val isBase = lower == "base.apk" ||
                        lower == "base-master.apk" ||
                        BASE_MASTER_INDEXED_REGEX.matches(lower) ||
                        lower == "universal.apk" ||
                        (jsonPackageName?.let { lower == "${it.lowercase(Locale.ROOT)}.apk" } == true)

                    val shortSplitName = if (isBase && splitIndex == 0) "base.apk" else "s${splitIndex}.apk"
                    splitIndex++

                    rawApks.add(
                        StagedApkItem(
                            splitName = shortSplitName,
                            sourceLabel = baseName,
                            sizeBytes = exactSize,
                            zipEntry = entry,
                            isBaseCandidate = isBase
                        )
                    )
                } else if (name.endsWith(".obb", ignoreCase = true)) {
                    val obbSize = resolveEntrySize(openArchive, entry)
                    val fromManifest = manifestExpansions[name.trimStart('/').lowercase(Locale.ROOT)]
                    val fromPath = OBB_PATH_REGEX.find(name)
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
                                zipEntry = entry
                            )
                        )
                    }
                }
            }

            if (!isBundleArchive) {
                if (!hasRootAndroidManifest) {
                    error("Archive does not contain any .apk files or an AndroidManifest.xml.")
                }
                val apkMeta = stagedFileForSingleApk?.let { readPackageArchiveMetadata(appContext, it) }
                    ?: readManifestFromZipArchive(openArchive)?.let {
                        ArchiveMetadata(null, it.packageName, it.versionName, it.versionCode)
                    }
                val resolvedLabel = apkMeta?.appLabel
                    ?: resolveInstalledAppLabel(appContext, apkMeta?.packageName)
                val size = stagedFileForSingleApk?.length()?.takeIf { it > 0L } ?: queryFileSize(appContext, uri)
                openArchive.close()
                archive = null

                val singleItem = StagedApkItem(
                    splitName = "base.apk",
                    sourceLabel = originalName,
                    sizeBytes = size,
                    sourceUri = if (stagedFileForSingleApk == null) uri else null,
                    localFile = stagedFileForSingleApk,
                    isBaseCandidate = true
                )
                return@withContext PreparedPackageBundle(
                    workDir = workDir,
                    zipArchive = null,
                    displayTitle = originalName,
                    formatLabel = "Single APK",
                    variantSummary = null,
                    appLabel = resolvedLabel,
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
                    .thenBy {
                        detectAbi(it.sourceLabel) != null ||
                            detectDpi(it.sourceLabel) != null ||
                            detectLang(it.sourceLabel) != null
                    }
                    .thenByDescending { it.sizeBytes }
            )
            val filtered = filterCompatibleSplits(appContext, sortedAll)

            var resolvedAppLabel = jsonAppName
            var resolvedPkg = jsonPackageName
            var resolvedVerName = jsonVersionName
            var resolvedVerCode = jsonVersionCode

            if (resolvedPkg == null) {
                val baseEntry = (filtered.firstOrNull() ?: sortedAll.first()).zipEntry
                if (baseEntry != null) {
                    runCatching {
                        openArchive.openEntry(baseEntry).use { apkStream ->
                            readManifestFromApkStream(apkStream)?.let { parsed ->
                                if (resolvedPkg == null) resolvedPkg = parsed.packageName
                                if (resolvedVerName == null) resolvedVerName = parsed.versionName
                                if (resolvedVerCode == null) resolvedVerCode = parsed.versionCode
                            }
                        }
                    }
                }
            }
            if (resolvedAppLabel == null) {
                resolvedAppLabel = resolveInstalledAppLabel(appContext, resolvedPkg)
            }

            val ext = originalName.substringAfterLast('.', "").uppercase(Locale.ROOT)
            val baseFormat = when (ext) {
                "APKS", "XAPK", "APKM", "ASPK", "APKB", "ZIP" -> "$ext Bundle"
                else -> "Split APK Bundle"
            }
            val formatLabel = if (workDir == null) "$baseFormat (zero-copy)" else baseFormat

            PreparedPackageBundle(
                workDir = workDir,
                zipArchive = openArchive,
                displayTitle = originalName,
                formatLabel = formatLabel,
                variantSummary = null,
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
            runCatching { archive?.close() }
            runCatching { workDir?.deleteRecursively() }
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

                val resolvedFile = resolveReadableFileFromUri(context, uri)
                val directSize = resolvedFile?.length()?.takeIf { it > 0L } ?: queryFileSize(context, uri)
                if (directSize > 0L) {
                    onLog("Zero-copy stream ready for $name (${index + 1}/${uris.size}, ${formatBytes(directSize)}).")
                    items.add(
                        StagedApkItem(
                            splitName = shortSplitName,
                            sourceLabel = name,
                            sizeBytes = directSize,
                            sourceUri = uri,
                            localFile = resolvedFile,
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
            val first = sorted.first()
            val meta = first.localFile?.let { readPackageArchiveMetadata(context, it) }
                ?: first.sourceUri?.let { readSingleApkMetadataZeroCopy(context, it, first.localFile) }
            val resolvedLabel = meta?.appLabel ?: resolveInstalledAppLabel(context, meta?.packageName)

            return PreparedPackageBundle(
                workDir = workDir,
                zipArchive = null,
                displayTitle = "${sorted.size} selected APK files",
                formatLabel = "Multi-APK Selection",
                variantSummary = null,
                appLabel = resolvedLabel,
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

    private class PersistentAdbShell(
        private val stream: AdbStream
    ) : Closeable {
        private val out = stream.openOutputStream()
        private val linesChannel = Channel<String>(capacity = CHANNEL_LINE_CAPACITY)
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var cmdSeq = 0

        init {
            ioScope.launch {
                val input = stream.openInputStream()
                val lineBuf = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var lineTruncated = false
                try {
                    while (isActive && !stream.isClosed) {
                        val read = try {
                            input.read(buf)
                        } catch (e: IOException) {
                            val msg = e.message.orEmpty()
                            if (stream.isClosed || msg.contains("Stream closed", ignoreCase = true)) {
                                break
                            }
                            throw e
                        }
                        if (read < 0) break
                        for (i in 0 until read) {
                            val b = buf[i].toInt() and 0xFF
                            if (b == '\n'.code) {
                                val raw = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                                val line = if (lineTruncated) "$raw ... [line truncated]" else raw
                                lineBuf.reset()
                                lineTruncated = false
                                linesChannel.send(line)
                            } else if (lineBuf.size() < MAX_LINE_BYTES) {
                                lineBuf.write(b)
                            } else {
                                lineTruncated = true
                            }
                        }
                    }
                    if (lineBuf.size() > 0) {
                        val raw = lineBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                        linesChannel.send(if (lineTruncated) "$raw ... [line truncated]" else raw)
                    }
                } catch (_: Throwable) {
                    // Closing linesChannel unblocks waiting receivers
                } finally {
                    linesChannel.close()
                }
            }
        }

        suspend fun runCommand(command: String, timeoutMs: Long = STEP_TIMEOUT_MS): String {
            val id = cmdSeq++
            val doneToken = "__ADB_D_${id}__"
            val cmdLine = "$command 2>&1; echo \"\"; echo \"__ADB_D_\"\"${id}__\"\n"
            out.write(cmdLine.toByteArray(Charsets.UTF_8))
            out.flush()

            val collected = ArrayList<String>()
            val result = withTimeoutOrNull(timeoutMs) {
                while (true) {
                    val line = linesChannel.receiveCatching().getOrNull()
                        ?: throw IOException("ADB shell closed while running: $command")
                    val trimmed = line.trim()
                    if (trimmed == doneToken) break
                    if (trimmed.contains("__ADB_D_") || trimmed.contains("__ADB_R_")) continue
                    if (trimmed.isNotEmpty()) collected.add(trimmed)
                }
                collected.joinToString("\n").trim()
            }
            if (result == null) {
                runCatching { stream.close() }
                throw IOException("Timed out after ${timeoutMs / 1000}s waiting for: $command")
            }
            return result
        }

        suspend fun runStreamCommand(
            command: String,
            expectedSize: Long,
            openInputStream: () -> InputStream,
            inactivityTimeoutMs: Long = STREAM_INACTIVITY_TIMEOUT_MS,
            onBytesWritten: (Int) -> Unit
        ): String {
            val id = cmdSeq++
            val readyToken = "__ADB_R_${id}__"
            val doneToken = "__ADB_D_${id}__"

            val cmdLine =
                "echo \"__ADB_R_\"\"${id}__\"; $command 2>&1; echo \"\"; echo \"__ADB_D_\"\"${id}__\"\n"
            out.write(cmdLine.toByteArray(Charsets.UTF_8))
            out.flush()

            val readySeen = withTimeoutOrNull(STEP_TIMEOUT_MS) {
                while (true) {
                    val line = linesChannel.receiveCatching().getOrNull()
                        ?: throw IOException("ADB shell closed before starting: $command")
                    if (line.trim() == readyToken) return@withTimeoutOrNull true
                }
                false
            }
            if (readySeen != true) {
                runCatching { stream.close() }
                throw IOException("Timed out waiting for shell ready before: $command")
            }

            val collected = ArrayList<String>()
            var doneSeenEarly = false
            val lastProgressAt = AtomicLong(System.currentTimeMillis())

            val watchdog: Job = ioScope.launch {
                while (isActive) {
                    delay(2_000L)
                    if (System.currentTimeMillis() - lastProgressAt.get() > inactivityTimeoutMs) {
                        Log.w(TAG, "Stream write watchdog triggered for: $command")
                        runCatching { stream.close() }
                        break
                    }
                }
            }

            try {
                val buf = ByteArray(WRITE_CHUNK_SIZE)
                var remaining = expectedSize
                openInputStream().use { input ->
                    while (remaining > 0L) {
                        coroutineContext.ensureActive()

                        while (true) {
                            val polled = linesChannel.tryReceive().getOrNull() ?: break
                            val t = polled.trim()
                            if (t == doneToken) {
                                doneSeenEarly = true
                                break
                            } else if (t.isNotEmpty() && !t.contains("__ADB_D_") && !t.contains("__ADB_R_")) {
                                collected.add(t)
                            }
                        }
                        if (doneSeenEarly) {
                            throw IOException(
                                "Installer stopped early ($remaining bytes left): " +
                                    collected.joinToString("\n").ifEmpty { "no output" }
                            )
                        }

                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val read = input.read(buf, 0, toRead)
                        if (read < 0) break
                        if (read == 0) continue

                        out.write(buf, 0, read)
                        lastProgressAt.set(System.currentTimeMillis())
                        remaining -= read
                        onBytesWritten(read)
                    }
                }
                out.flush()
                lastProgressAt.set(System.currentTimeMillis())
                if (remaining > 0L) {
                    throw IOException("Unexpected EOF while streaming ($remaining bytes short).")
                }
            } finally {
                watchdog.cancel()
            }

            val output = withTimeoutOrNull(STEP_TIMEOUT_MS) {
                if (!doneSeenEarly) {
                    while (true) {
                        val line = linesChannel.receiveCatching().getOrNull()
                            ?: throw IOException("ADB shell closed waiting for result of: $command")
                        val trimmed = line.trim()
                        if (trimmed == doneToken) break
                        if (trimmed.isNotEmpty() && !trimmed.contains("__ADB_D_") && !trimmed.contains("__ADB_R_")) {
                            collected.add(trimmed)
                        }
                    }
                }
                collected.joinToString("\n").trim()
            }
            if (output == null) {
                runCatching { stream.close() }
                throw IOException("Timed out waiting for completion of: $command")
            }
            return output
        }

        override fun close() {
            runCatching { stream.close() }
            ioScope.cancel()
            linesChannel.close()
        }
    }

    suspend fun installBundle(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit,
        isBackgroundInstall: Boolean = false,
        restoreUsbDebugIfOriginallyOff: Boolean = true
    ): InstallResult = LocalAdbCommandRunner.withExclusiveAdbAccess(context) {
        installBundleInternal(
            context = context,
            bundle = bundle,
            options = options,
            onProgress = onProgress,
            onLog = onLog,
            isBackgroundInstall = isBackgroundInstall,
            restoreUsbDebugIfOriginallyOff = restoreUsbDebugIfOriginallyOff
        )
    }

    private suspend fun installBundleInternal(
        context: Context,
        bundle: PreparedPackageBundle,
        options: InstallOptions,
        onProgress: (percent: Int, step: String) -> Unit,
        onLog: (String) -> Unit,
        isBackgroundInstall: Boolean = false,
        restoreUsbDebugIfOriginallyOff: Boolean = true
    ): InstallResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val apksToInstall = if (options.installAllSplits) bundle.allApks else bundle.filteredApks
        if (apksToInstall.isEmpty()) {
            return@withContext InstallResult(false, bundle.packageName, "No APK files selected for installation.")
        }

        val usbDebugWasEnabled = AdbConnectionManager.isAdbEnabled(appContext)
        val devOptionsWasEnabled = DebuggingGuardManager.isDeveloperOptionsEnabled(appContext)
        val shouldRestoreUsbDebug = restoreUsbDebugIfOriginallyOff && !usbDebugWasEnabled

        if (isBackgroundInstall && !usbDebugWasEnabled) {
            val activeGuardedPkg = DebuggingGuardManager.getActiveGuardedForegroundPackage(appContext)
            if (activeGuardedPkg != null) {
                val msg = "Skipped ADB install: USB debugging is off while guarded app '$activeGuardedPkg' is in the foreground."
                onLog(msg)
                AdbLogStore.logInfo(
                    appContext,
                    "Installer",
                    "skip ADB (${bundle.packageName ?: bundle.displayTitle})",
                    msg,
                    exitCode = 0
                )
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = msg,
                    adbUnavailable = true
                )
            }
        }

        val totalBytes = apksToInstall.sumOf { it.sizeBytes } + bundle.obbFiles.sumOf { it.sizeBytes }
        var streamedSoFar = 0L

        val manager = AdbConnectionManager.getInstance(appContext)
        var endpoint: AdbEndpoint? = null
        var shell: PersistentAdbShell? = null
        var sessionId: String? = null
        var selfUpdateDetached = false

        suspend fun openPersistentShell(targetEndpoint: AdbEndpoint): PersistentAdbShell {
            val openJob = watchdogScope.async {
                manager.openStream("exec:sh -s")
            }
            val adbStream = withTimeoutOrNull(STEP_TIMEOUT_MS) { openJob.await() }
            if (adbStream == null) {
                runCatching { manager.disconnect() }
                openJob.cancel()
                throw IOException("Timed out opening exec:sh -s on ${targetEndpoint.describe()}.")
            }
            return PersistentAdbShell(adbStream)
        }

        return@withContext try {
            onProgress(2, "Connecting to local ADB...")
            val readyEndpoint = ensureAdbReadyForInstall(
                context = appContext,
                manager = manager,
                onLog = onLog,
                notifyGuardExternalReenable = !shouldRestoreUsbDebug
            ) ?: return@withContext InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = "Could not connect to local ADB (port 5555 or Wireless Debugging). Open the app and enable tcpip 5555 first.",
                adbUnavailable = true
            ).also { AdbLogStore.logError(appContext, "Installer", "connect ADB (${bundle.packageName ?: bundle.displayTitle})", it.message) }
            endpoint = readyEndpoint
            onProgress(5, "Creating install session...")
            val createCmd = buildInstallCreateCommand(options, apksToInstall.sumOf { it.sizeBytes })
            onLog("> $createCmd")

            var activeEndpoint = readyEndpoint
            var createOutput = try {
                val opened = openPersistentShell(activeEndpoint)
                shell = opened
                opened.runCommand(createCmd, STEP_TIMEOUT_MS)
            } catch (firstErr: Exception) {
                if (activeEndpoint is AdbEndpoint.Tcp) {
                    onLog("Failed on ${activeEndpoint.describe()} (${firstErr.message}); retrying via Wireless ADB (mDNS)...")
                    runCatching { shell?.close() }
                    shell = null
                    runCatching { manager.disconnect() }
                    if (!connectToEndpoint(appContext, manager, AdbEndpoint.AutoMdns)) {
                        throw firstErr
                    }
                    activeEndpoint = AdbEndpoint.AutoMdns
                    endpoint = activeEndpoint
                    val opened = openPersistentShell(activeEndpoint)
                    shell = opened
                    opened.runCommand(createCmd, STEP_TIMEOUT_MS)
                } else {
                    throw firstErr
                }
            }

            onLog(createOutput.ifEmpty { "(no output)" })

            val match = SESSION_ID_REGEX.find(createOutput)
            val parsedSessionId = match?.groupValues?.getOrNull(1)
            sessionId = parsedSessionId
            if (parsedSessionId.isNullOrEmpty() || !createOutput.contains("Success", ignoreCase = true)) {
                AdbLogStore.logError(appContext, "Installer", createCmd, createOutput.ifEmpty { "empty response" }, exitCode = 1, endpoint = activeEndpoint.describe())
                return@withContext InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = "Failed to create install session: ${createOutput.ifEmpty { "empty response" }}"
                )
            }

            AdbLogStore.logDebug(appContext, "Installer", createCmd, createOutput, exitCode = 0, endpoint = activeEndpoint.describe())
            val activeShell = shell ?: error("ADB shell unavailable")

            for ((idx, item) in apksToInstall.withIndex()) {
                coroutineContext.ensureActive()
                val label = "${item.sourceLabel} (${formatBytes(item.sizeBytes)})"
                onLog("Streaming [${idx + 1}/${apksToInstall.size}] $label...")

                val writeCmd = "cmd package install-write -S ${item.sizeBytes} $parsedSessionId ${item.splitName} -"
                val writeResponse = activeShell.runStreamCommand(
                    command = writeCmd,
                    expectedSize = item.sizeBytes,
                    openInputStream = {
                        when {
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
                    },
                    inactivityTimeoutMs = STREAM_INACTIVITY_TIMEOUT_MS
                ) { delta ->
                    streamedSoFar += delta
                    val pct = if (totalBytes > 0L) {
                        (5 + ((streamedSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                    } else {
                        50
                    }
                    onProgress(pct, "Streaming [${idx + 1}/${apksToInstall.size}] ${item.sourceLabel} ($pct%)...")
                }
                onLog(writeResponse.ifEmpty { "(no output)" })

                if (!writeResponse.contains("Success", ignoreCase = true)) {
                    AdbLogStore.logError(appContext, "Installer", writeCmd, writeResponse.ifEmpty { "empty response" }, exitCode = 1, endpoint = activeEndpoint.describe())
                    abandonSessionQuietly(activeShell, parsedSessionId)
                    sessionId = null
                    return@withContext InstallResult(
                        success = false,
                        packageName = bundle.packageName,
                        message = "Failed streaming ${item.sourceLabel}: ${writeResponse.ifEmpty { "empty response" }}"
                    )
                }
            }

            if (bundle.obbFiles.isNotEmpty() && bundle.zipArchive != null) {
                for ((idx, obb) in bundle.obbFiles.withIndex()) {
                    coroutineContext.ensureActive()
                    onLog("Copying OBB [${idx + 1}/${bundle.obbFiles.size}] ${obb.fileName} (${formatBytes(obb.sizeBytes)})...")
                    val dirPath = "/sdcard/Android/obb/${obb.packageName}"
                    val destPath = "$dirPath/${obb.fileName}"
                    activeShell.runCommand("mkdir -p \"$dirPath\"", STEP_TIMEOUT_MS)
                    val obbCmd = "head -c ${obb.sizeBytes} > \"$destPath\" && echo OK"
                    val obbResponse = activeShell.runStreamCommand(
                        command = obbCmd,
                        expectedSize = obb.sizeBytes,
                        openInputStream = { bundle.zipArchive.openEntry(obb.zipEntry) },
                        inactivityTimeoutMs = STREAM_INACTIVITY_TIMEOUT_MS
                    ) { delta ->
                        streamedSoFar += delta
                        val pct = if (totalBytes > 0L) {
                            (5 + ((streamedSoFar * 85L) / totalBytes).toInt()).coerceIn(5, 90)
                        } else {
                            88
                        }
                        onProgress(pct, "Copying OBB ${obb.fileName} ($pct%)...")
                    }
                    onLog("OBB result: ${obbResponse.ifEmpty { "(no output)" }}")
                    AdbLogStore.logDebug(appContext, "Installer", "copy OBB ${obb.fileName}", obbResponse.ifEmpty { "(no output)" }, endpoint = activeEndpoint.describe())
                }
            }

            val isSelfUpdate = !bundle.packageName.isNullOrBlank() &&
                bundle.packageName.equals(appContext.packageName, ignoreCase = true)

            if (isSelfUpdate) {
                onProgress(95, "Detaching self-update commit...")
                val prevVer = appContext.readSelfVersionLabel()
                AdbConnectionManager.markSelfUpdatePending(appContext, prevVer)

                val postCommitRestore = if (shouldRestoreUsbDebug) {
                    buildString {
                        append("; settings put global adb_enabled 0")
                        if (!devOptionsWasEnabled) {
                            append("; settings put global development_settings_enabled 0")
                        }
                    }
                } else {
                    ""
                }
                val detachedCommitCmd =
                    "if command -v setsid >/dev/null 2>&1; then " +
                        "setsid sh -c 'trap \"\" HUP PIPE; sleep 1; cmd package install-commit $parsedSessionId$postCommitRestore' </dev/null >/dev/null 2>&1 & " +
                        "else (trap '' HUP PIPE; sleep 1; cmd package install-commit $parsedSessionId$postCommitRestore) </dev/null >/dev/null 2>&1 & fi; " +
                        "echo DETACHED"

                onLog("Self-update detected (${appContext.packageName}); detaching install-commit $parsedSessionId...")
                val detachOut = activeShell.runCommand(detachedCommitCmd, STEP_TIMEOUT_MS)
                onLog(detachOut.ifEmpty { "(no output)" })

                AdbLogStore.append(appContext, if (detachOut.contains("DETACHED", ignoreCase = true)) AdbLogStore.LEVEL_INFO else AdbLogStore.LEVEL_ERROR, "Installer", "detached install-commit $parsedSessionId (${bundle.packageName})", if (detachOut.contains("DETACHED", ignoreCase = true)) 0 else 1, activeEndpoint.describe(), detachOut.ifEmpty { "(no output)" })
                if (detachOut.contains("DETACHED", ignoreCase = true)) {
                    sessionId = null
                    selfUpdateDetached = true
                    onProgress(100, "Finalizing self-update...")
                    return@withContext InstallResult(
                        success = true,
                        packageName = bundle.packageName,
                        message = "Self-update commit detached. App will close momentarily and notify once updated.",
                        selfUpdateDetached = true
                    )
                } else {
                    AdbConnectionManager.clearSelfUpdatePending(appContext)
                    abandonSessionQuietly(activeShell, parsedSessionId)
                    sessionId = null
                    return@withContext InstallResult(
                        success = false,
                        packageName = bundle.packageName,
                        message = "Failed to detach self-update commit: ${detachOut.ifEmpty { "empty response" }}"
                    )
                }
            }

            onProgress(94, "Committing installation (${apksToInstall.size} APK(s))...")
            val commitCmd = "cmd package install-commit $parsedSessionId"
            onLog("> $commitCmd")
            val commitOutput = activeShell.runCommand(commitCmd, COMMIT_TIMEOUT_MS)
            val commitOk = commitOutput.contains("Success", ignoreCase = true)
            AdbLogStore.append(appContext, if (commitOk) AdbLogStore.LEVEL_INFO else AdbLogStore.LEVEL_ERROR, "Installer", "$commitCmd (${bundle.packageName ?: bundle.displayTitle})", if (commitOk) 0 else 1, activeEndpoint.describe(), commitOutput.ifEmpty { "(no output)" })
            onLog(commitOutput.ifEmpty { "(no output)" })

            if (commitOutput.contains("Success", ignoreCase = true)) {
                sessionId = null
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
                abandonSessionQuietly(activeShell, parsedSessionId)
                sessionId = null
                InstallResult(
                    success = false,
                    packageName = bundle.packageName,
                    message = commitOutput.ifEmpty { "Installation failed (empty response)." }
                )
            }
        } catch (e: CancellationException) {
            runCatching { shell?.close() }
            shell = null
            val ep = endpoint
            if (ep != null) {
                sessionId?.let { id ->
                    withContext(NonCancellable) {
                        withTimeoutOrNull(5_000L) {
                            abandonSessionFresh(appContext, manager, ep, id)
                        }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Install error", e)
            val errMsg = e.message.orEmpty()
            val epLabel = endpoint?.describe()
            if (errMsg.contains("ADB shell closed", ignoreCase = true) || errMsg.contains("Stream closed", ignoreCase = true) || errMsg.contains("Broken pipe", ignoreCase = true)) {
                AdbLogStore.logShellCrash(appContext, "Installer", "install ${bundle.packageName ?: bundle.displayTitle}", errMsg.ifBlank { "ADB shell closed unexpectedly during install" }, endpoint = epLabel, throwable = e)
            } else {
                AdbLogStore.logError(appContext, "Installer", "install ${bundle.packageName ?: bundle.displayTitle}", errMsg.ifBlank { e.javaClass.simpleName }, exitCode = -1, endpoint = epLabel)
            }
            runCatching { shell?.close() }
            shell = null
            val ep = endpoint
            if (ep != null) {
                sessionId?.let { abandonSessionFresh(appContext, manager, ep, it) }
            }
            InstallResult(
                success = false,
                packageName = bundle.packageName,
                message = e.message ?: "Unknown installation error"
            )
        } finally {
            if (shouldRestoreUsbDebug && !selfUpdateDetached &&
                !AdbConnectionManager.hasWriteSecureSettings(appContext) &&
                AdbConnectionManager.isAdbEnabled(appContext)
            ) {
                val activeShell = shell
                if (activeShell != null) {
                    withContext(NonCancellable) {
                        runCatching {
                            val cmd = if (!devOptionsWasEnabled) {
                                "settings put global adb_enabled 0; settings put global development_settings_enabled 0"
                            } else {
                                "settings put global adb_enabled 0"
                            }
                            activeShell.runCommand(cmd, 5_000L)
                        }
                    }
                }
            }
            runCatching { shell?.close() }
            runCatching { manager.disconnect() }
            if (shouldRestoreUsbDebug && !selfUpdateDetached && AdbConnectionManager.isAdbEnabled(appContext)) {
                withContext(NonCancellable) {
                    val restoredOff = AdbConnectionManager.restoreUsbDebuggingOffAfterTemporaryEnable(
                        context = appContext,
                        restoreDeveloperOptionsOff = !devOptionsWasEnabled
                    )
                    if (restoredOff) {
                        onLog("Restored USB debugging back OFF (was off before install).")
                        AdbLogStore.logInfo(
                            appContext,
                            "Installer",
                            "adb_enabled=0 (restore)",
                            "Restored USB debugging back OFF after install.",
                            exitCode = 0
                        )
                    }
                }
            }
        }
    }

    private fun resolveReadableFileFromUri(context: Context, uri: Uri): File? {
        fun readable(path: String?): File? {
            if (path.isNullOrBlank()) return null
            val f = File(path)
            return if (f.isFile && f.canRead()) f else null
        }

        if (uri.scheme.equals("file", ignoreCase = true)) return readable(uri.path)
        if (!uri.scheme.equals("content", ignoreCase = true)) return null

        if (DocumentsContract.isDocumentUri(context, uri)) {
            val authority = uri.authority.orEmpty()
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()

            if (authority == "com.android.externalstorage.documents") {
                val parts = docId.split(':', limit = 2)
                if (parts.size == 2) {
                    val type = parts[0]
                    val relPath = parts[1].trimStart('/')
                    val baseDir = if (type.equals("primary", ignoreCase = true)) {
                        Environment.getExternalStorageDirectory().absolutePath
                    } else {
                        "/storage/$type"
                    }
                    readable("$baseDir/$relPath")?.let { return it }
                }
            } else if (authority == "com.android.providers.downloads.documents") {
                if (docId.startsWith("raw:")) {
                    readable(docId.removePrefix("raw:"))?.let { return it }
                }
                if (docId.startsWith("msf:")) {
                    docId.removePrefix("msf:").toLongOrNull()?.let { id ->
                        queryMediaStoreDataPath(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                            ?.let { readable(it)?.let { f -> return f } }
                    }
                }
            } else if (authority == "com.android.providers.media.documents") {
                val parts = docId.split(':', limit = 2)
                if (parts.size == 2) {
                    parts[1].toLongOrNull()?.let { id ->
                        queryMediaStoreDataPath(context, MediaStore.Files.getContentUri("external"), id)
                            ?.let { readable(it)?.let { f -> return f } }
                    }
                }
            }
        }

        queryDataColumn(context, uri)?.let { readable(it)?.let { f -> return f } }

        val rawPath = uri.path.orEmpty()
        if (rawPath.startsWith("/storage/") || rawPath.startsWith("/sdcard/")) {
            readable(rawPath)?.let { return it }
        }
        val extRoot = Environment.getExternalStorageDirectory().absolutePath
        for (prefix in listOf("/external_files/", "/external_storage_root/", "/external/", "/sdcard/")) {
            if (rawPath.startsWith(prefix)) {
                readable("$extRoot/${rawPath.removePrefix(prefix)}")?.let { return it }
            }
        }
        if (rawPath.startsWith("/root/")) {
            readable("/${rawPath.removePrefix("/root/")}")?.let { return it }
        }

        return null
    }

    private fun queryMediaStoreDataPath(context: Context, baseUri: Uri, id: Long): String? {
        return queryDataColumn(context, ContentUris.withAppendedId(baseUri, id))
    }

    private fun queryDataColumn(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf("_data"), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex("_data")
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun readSingleApkMetadataZeroCopy(
        context: Context,
        uri: Uri,
        resolvedFile: File?
    ): ArchiveMetadata? {
        resolvedFile?.let { f ->
            readPackageArchiveMetadata(context, f)?.let { return it }
        }

        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (pfd != null) {
            val fromChannel = runCatching {
                ChannelZipSource(pfd, "apk-inspect").use { zip ->
                    readManifestFromZipArchive(zip)?.let {
                        ArchiveMetadata(null, it.packageName, it.versionName, it.versionCode)
                    }
                }
            }.onFailure {
                runCatching { pfd.close() }
            }.getOrNull()
            if (fromChannel != null) return fromChannel
        }

        // Streaming fallback for non-seekable content:// URIs
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                readManifestFromApkStream(stream)?.let {
                    ArchiveMetadata(null, it.packageName, it.versionName, it.versionCode)
                }
            }
        }.getOrNull()
    }

    private fun readManifestFromZipArchive(archive: ZipArchiveSource): ParsedApkManifest? {
        val manifestEntry = archive.entries.firstOrNull {
            !it.isDirectory && it.name == "AndroidManifest.xml"
        } ?: return null
        return runCatching {
            archive.openEntry(manifestEntry).use { input ->
                val bytes = readBoundedBytes(input, 2 * 1024 * 1024)
                AxmlManifestParser.parse(bytes)
            }
        }.getOrNull()
    }

    private fun readManifestFromApkStream(apkInputStream: InputStream): ParsedApkManifest? {
        return runCatching {
            ZipInputStream(apkInputStream).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == "AndroidManifest.xml") {
                        val bytes = readBoundedBytes(zis, 2 * 1024 * 1024)
                        return@use AxmlManifestParser.parse(bytes)
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n < 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
    }

    private fun resolveEntrySize(archive: ZipArchiveSource, entry: ZipEntryMeta): Long {
        if (entry.uncompressedSize >= 0L) return entry.uncompressedSize
        var count = 0L
        val buf = ByteArray(BUFFER_SIZE)
        archive.openEntry(entry).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                count += n
            }
        }
        return count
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
        val connectJob = watchdogScope.async {
            when (endpoint) {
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
        val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connectJob.await() }
        if (ok == true) return true
        runCatching { manager.disconnect() }
        connectJob.cancel()
        return false
    }

    private suspend fun ensureAdbReadyForInstall(
        context: Context,
        manager: AbsAdbConnectionManager,
        onLog: (String) -> Unit,
        notifyGuardExternalReenable: Boolean = true
    ): AdbEndpoint? {
        var portOpen = AdbConnectionManager.isTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT)
        if (!portOpen &&
            !AdbConnectionManager.isAdbEnabled(context) &&
            AdbConnectionManager.hasWriteSecureSettings(context)
        ) {
            onLog("Port 5555 is closed and USB debugging is off; enabling USB debugging to reopen port 5555 offline...")
            portOpen = AdbConnectionManager.tryReopenTcpipViaUsbDebugging(
                context = context,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                notifyGuardExternalReenable = notifyGuardExternalReenable
            )
        }

        if (portOpen) {
            onLog("Port 5555 is open; connecting to 127.0.0.1:5555...")
            val tcp = AdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
            if (connectToEndpoint(context, manager, tcp)) {
                AdbConnectionManager.ensureAdbEnabled(
                    context = context,
                    connectedManager = manager,
                    notifyGuardExternalReenable = notifyGuardExternalReenable
                )
                AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(context, manager)
                return tcp
            }
        }

        if (!AdbConnectionManager.isPaired(context)) {
            onLog("Port 5555 is closed and Wireless ADB is not paired.")
            return null
        }
        if (!AdbConnectionManager.isWifiConnected(context)) {
            onLog("Port 5555 is closed and Wi-Fi is disconnected; Wireless ADB unavailable.")
            return null
        }
        if (!AdbConnectionManager.hasLocalNetworkPermission(context)) {
            onLog("Port 5555 is closed and Local Network permission is not granted.")
            return null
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
            AdbConnectionManager.sendTcpipSafely(context, manager, AdbConnectionManager.DEFAULT_TCPIP_PORT)
            runCatching { manager.disconnect() }

            if (AdbConnectionManager.waitForTcpipPortOpen(context, AdbConnectionManager.DEFAULT_TCPIP_PORT, 8_000L)) {
                AdbConnectionManager.ensureAdbEnabled(
                    context = context,
                    notifyGuardExternalReenable = notifyGuardExternalReenable
                )
                val tcp = AdbEndpoint.Tcp("127.0.0.1", AdbConnectionManager.DEFAULT_TCPIP_PORT)
                if (connectToEndpoint(context, manager, tcp)) {
                    AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(context, manager)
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
        args.add("cmd package install-create")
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

    private suspend fun abandonSessionQuietly(shell: PersistentAdbShell, sessionId: String) {
        runCatching {
            shell.runCommand("cmd package install-abandon $sessionId", 5_000L)
        }
    }

    private suspend fun abandonSessionFresh(
        context: Context,
        manager: AbsAdbConnectionManager,
        endpoint: AdbEndpoint,
        sessionId: String
    ) {
        runCatching {
            if (connectToEndpoint(context, manager, endpoint)) {
                manager.openStream("exec:cmd package install-abandon $sessionId").use { stream ->
                    AdbConnectionManager.readStreamText(stream)
                }
            }
        }
    }

    private fun filterCompatibleSplits(
        context: Context,
        allApks: List<StagedApkItem>
    ): List<StagedApkItem> {
        if (allApks.size <= 1) return allApks

        val masterVariants = allApks.mapNotNull { item ->
            MASTER_VARIANT_REGEX.matchEntire(item.sourceLabel)?.let { m ->
                m.groupValues[1].toIntOrNull() ?: 1
            }
        }.distinct()
        val workingApks = if (masterVariants.size >= 2) {
            val targetNum = masterVariants.maxOrNull() ?: 1
            allApks.filter { item ->
                val num = VARIANT_SUFFIX_REGEX.matchEntire(item.sourceLabel)?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 1
                num == targetNum
            }.ifEmpty { allApks }
        } else {
            allApks
        }

        val abiByItem = workingApks.associateWith { detectAbi(it.sourceLabel) }
        val presentAbis = abiByItem.values.filterNotNull().distinct()
        val chosenAbi = if (presentAbis.size >= 2) {
            Build.SUPPORTED_ABIS.firstOrNull { supported ->
                presentAbis.any { it.equals(supported, ignoreCase = true) }
            }
        } else {
            null
        }

        val dpiByItem = workingApks.associateWith { detectDpi(it.sourceLabel) }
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

        val langByItem = workingApks.associateWith { item ->
            if (abiByItem[item] != null || dpiByItem[item] != null) null else detectLang(item.sourceLabel)
        }
        val presentLangs = langByItem.values.filterNotNull().distinct()
        val allowedLangs = if (presentLangs.size >= 3) {
            val deviceLangs = getDeviceAllowedLanguages(context)
            if (presentLangs.any { it in deviceLangs }) deviceLangs else null
        } else {
            null
        }

        val filtered = workingApks.filter { item ->
            val itemAbi = abiByItem[item]
            val abiOk = chosenAbi == null || itemAbi == null || itemAbi.equals(chosenAbi, ignoreCase = true)
            val itemDpi = dpiByItem[item]
            val dpiOk = chosenDpi == null || itemDpi == null || itemDpi == chosenDpi
            val itemLang = langByItem[item]
            val langOk = allowedLangs == null || itemLang == null || itemLang in allowedLangs
            abiOk && dpiOk && langOk
        }

        return filtered.ifEmpty { workingApks }
    }

    private fun getDeviceAllowedLanguages(context: Context): Set<String> {
        val allowed = HashSet<String>()
        allowed.add("en")

        val locales = context.resources.configuration.locales
        for (i in 0 until locales.size()) {
            val lang = locales.get(i)?.language?.lowercase(Locale.ROOT).orEmpty()
            if (lang.isNotEmpty()) addLangWithLegacyAliases(allowed, lang)
        }
        val defaultLang = Locale.getDefault().language.lowercase(Locale.ROOT)
        if (defaultLang.isNotEmpty()) addLangWithLegacyAliases(allowed, defaultLang)

        return allowed
    }

    private fun addLangWithLegacyAliases(target: MutableSet<String>, lang: String) {
        target.add(lang)
        when (lang) {
            "id" -> target.add("in")
            "in" -> target.add("id")
            "he" -> target.add("iw")
            "iw" -> target.add("he")
            "yi" -> target.add("ji")
            "ji" -> target.add("yi")
            "fil" -> target.add("tl")
            "tl" -> target.add("fil")
        }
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

    private fun detectLang(fileName: String): String? {
        for (pattern in LANG_SPLIT_PATTERNS) {
            val match = pattern.find(fileName) ?: continue
            val raw = (match.groupValues.getOrNull(1)?.takeIf { it.isNotEmpty() }
                ?: match.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() })
                ?.lowercase(Locale.ROOT)
                ?: continue
            if (raw in KNOWN_LANG_CODES) return raw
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
            val info: PackageInfo = pm.getPackageArchiveInfoCompat(apkFile.absolutePath, 0L)
                ?: return@runCatching null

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
        val clean = raw.substringAfterLast('/').replace(UNSAFE_FILENAME_REGEX, "_")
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

