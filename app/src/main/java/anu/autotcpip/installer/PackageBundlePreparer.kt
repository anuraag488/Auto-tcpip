package anu.autotcpip.installer

import android.content.Context
import android.net.Uri
import anu.autotcpip.AdbPackageInstaller
import anu.autotcpip.AxmlManifestParser
import anu.autotcpip.BundleToolTocParser
import anu.autotcpip.ChannelZipSource
import anu.autotcpip.FileZipSource
import anu.autotcpip.PreparedPackageBundle
import anu.autotcpip.StagedApkItem
import anu.autotcpip.StagedObbItem
import anu.autotcpip.TocSelectedApk
import anu.autotcpip.ZipArchiveSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

internal object PackageBundlePreparer {

    val SAFE_PKG_REGEX = Regex("""^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$""")
    val SAFE_OBB_NAME_REGEX = Regex("""^[A-Za-z0-9._-]+\.obb$""", RegexOption.IGNORE_CASE)
    private val BASE_MASTER_INDEXED_REGEX = Regex("""base-master_\d+\.apk""")
    private val OBB_PATH_REGEX = Regex("""Android/obb/([^/]+)/([^/]+\.obb)$""", RegexOption.IGNORE_CASE)

    suspend fun peekPackageName(
        context: Context,
        uris: List<Uri>
    ): String? = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext null
        val appContext = context.applicationContext

        if (uris.size > 1) {
            val candidate = uris.firstOrNull { uri ->
                val n = PackageUriResolver.queryDisplayName(appContext, uri)?.lowercase(Locale.ROOT).orEmpty()
                n == "base.apk" || n.contains("base-master")
            } ?: uris.first()
            val resolved = PackageUriResolver.resolveReadableFileFromUri(appContext, candidate)
            return@withContext PackageUriResolver.readSingleApkMetadataZeroCopy(appContext, candidate, resolved)?.packageName
        }

        val uri = uris.first()
        val originalName = PackageUriResolver.queryDisplayName(appContext, uri) ?: "package.apk"
        val mimeType = runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val resolvedFile = PackageUriResolver.resolveReadableFileFromUri(appContext, uri)
        val isDirectApk = originalName.endsWith(".apk", ignoreCase = true) ||
            mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

        if (isDirectApk) {
            return@withContext PackageUriResolver.readSingleApkMetadataZeroCopy(appContext, uri, resolvedFile)?.packageName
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
                    val bytes = openArchive.openEntry(tocEntry).use { PackageUriResolver.readBoundedBytes(it, 8 * 1024 * 1024) }
                    BundleToolTocParser.parse(bytes)?.packageName
                }.getOrNull()
                if (!pkg.isNullOrBlank()) return@withContext pkg
            }

            // 2. XAPK manifest.json
            fileEntries.firstOrNull {
                it.name.equals("manifest.json", ignoreCase = true) || it.name.endsWith("/manifest.json", ignoreCase = true)
            }?.let { entry ->
                val pkg = runCatching {
                    val txt = String(
                        openArchive.openEntry(entry).use { PackageUriResolver.readBoundedBytes(it, 2 * 1024 * 1024) },
                        Charsets.UTF_8
                    )
                    JSONObject(txt).optString("package_name").takeIf { it.isNotBlank() }
                }.getOrNull()
                if (!pkg.isNullOrBlank()) return@withContext pkg
            }

            // 3. APKM info.json
            fileEntries.firstOrNull {
                it.name.equals("info.json", ignoreCase = true) || it.name.endsWith("/info.json", ignoreCase = true)
            }?.let { entry ->
                val pkg = runCatching {
                    val txt = String(
                        openArchive.openEntry(entry).use { PackageUriResolver.readBoundedBytes(it, 2 * 1024 * 1024) },
                        Charsets.UTF_8
                    )
                    JSONObject(txt).optString("pname").takeIf { it.isNotBlank() }
                }.getOrNull()
                if (!pkg.isNullOrBlank()) return@withContext pkg
            }

            // 4. Renamed single APK (root AndroidManifest.xml)
            PackageUriResolver.readManifestFromZipArchive(openArchive)?.packageName?.takeIf { it.isNotBlank() }?.let {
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
                    openArchive.openEntry(baseEntry).use { PackageUriResolver.readManifestFromApkStream(it)?.packageName }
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
                            val bytes = PackageUriResolver.readBoundedBytes(zis, 2 * 1024 * 1024)
                            AxmlManifestParser.parse(bytes)?.packageName?.takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                        name.equals("toc.pb", ignoreCase = true) || name.endsWith("/toc.pb", ignoreCase = true) -> {
                            val bytes = PackageUriResolver.readBoundedBytes(zis, 8 * 1024 * 1024)
                            BundleToolTocParser.parse(bytes)?.packageName?.takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                        name.equals("manifest.json", ignoreCase = true) || name.endsWith("/manifest.json", ignoreCase = true) -> {
                            val txt = String(PackageUriResolver.readBoundedBytes(zis, 512 * 1024), Charsets.UTF_8)
                            JSONObject(txt).optString("package_name").takeIf { it.isNotBlank() }?.let { return@use it }
                        }
                        name.equals("info.json", ignoreCase = true) || name.endsWith("/info.json", ignoreCase = true) -> {
                            val txt = String(PackageUriResolver.readBoundedBytes(zis, 512 * 1024), Charsets.UTF_8)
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
        val originalName = PackageUriResolver.queryDisplayName(appContext, uri) ?: "package.apk"
        val mimeType = runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val resolvedFile = PackageUriResolver.resolveReadableFileFromUri(appContext, uri)

        val isDirectApk = originalName.endsWith(".apk", ignoreCase = true) ||
            mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

        if (isDirectApk) {
            val directSize = resolvedFile?.length()?.takeIf { it > 0L } ?: PackageUriResolver.queryFileSize(appContext, uri)
            if (directSize > 0L) {
                val accessNote = if (resolvedFile != null) {
                    "direct path ${resolvedFile.absolutePath}"
                } else {
                    "direct content URI stream"
                }
                onLog("Zero-copy ready for $originalName (${AdbPackageInstaller.formatBytes(directSize)}, $accessNote).")

                val apkMeta = PackageUriResolver.readSingleApkMetadataZeroCopy(appContext, uri, resolvedFile)
                val resolvedLabel = apkMeta?.appLabel
                    ?: AdbPackageInstaller.resolveInstalledAppLabel(appContext, apkMeta?.packageName)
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
                val staged = PackageUriResolver.copyUriToFile(
                    appContext,
                    uri,
                    File(workDir, PackageUriResolver.sanitizeFileName(originalName))
                )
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
                    openArchive.openEntry(tocEntry).use { PackageUriResolver.readBoundedBytes(it, 8 * 1024 * 1024) }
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
                            val size = PackageUriResolver.resolveEntrySize(openArchive, ze)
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
                                    PackageUriResolver.readManifestFromApkStream(apkStream)?.let { parsed ->
                                        if (resolvedPkg == null) resolvedPkg = parsed.packageName
                                        resolvedVerName = parsed.versionName
                                        resolvedVerCode = parsed.versionCode
                                    }
                                }
                            }
                        }

                        val resolvedAppLabel = AdbPackageInstaller.resolveInstalledAppLabel(appContext, resolvedPkg)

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
                    val txt = String(
                        openArchive.openEntry(manifestEntry).use { PackageUriResolver.readBoundedBytes(it, 2 * 1024 * 1024) },
                        Charsets.UTF_8
                    )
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
                    val txt = String(
                        openArchive.openEntry(infoEntry).use { PackageUriResolver.readBoundedBytes(it, 2 * 1024 * 1024) },
                        Charsets.UTF_8
                    )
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
                    val exactSize = PackageUriResolver.resolveEntrySize(openArchive, entry)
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
                    val obbSize = PackageUriResolver.resolveEntrySize(openArchive, entry)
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
                val apkMeta = stagedFileForSingleApk?.let { PackageUriResolver.readPackageArchiveMetadata(appContext, it) }
                    ?: PackageUriResolver.readManifestFromZipArchive(openArchive)?.let {
                        ArchiveMetadata(null, it.packageName, it.versionName, it.versionCode)
                    }
                val resolvedLabel = apkMeta?.appLabel
                    ?: AdbPackageInstaller.resolveInstalledAppLabel(appContext, apkMeta?.packageName)
                val size = stagedFileForSingleApk?.length()?.takeIf { it > 0L }
                    ?: PackageUriResolver.queryFileSize(appContext, uri)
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
                    .thenBy { SplitApkSelector.isConfigSplit(it.sourceLabel) }
                    .thenByDescending { it.sizeBytes }
            )
            val filtered = SplitApkSelector.filterCompatibleSplits(appContext, sortedAll)

            var resolvedAppLabel = jsonAppName
            var resolvedPkg = jsonPackageName
            var resolvedVerName = jsonVersionName
            var resolvedVerCode = jsonVersionCode

            if (resolvedPkg == null) {
                val baseEntry = (filtered.firstOrNull() ?: sortedAll.first()).zipEntry
                if (baseEntry != null) {
                    runCatching {
                        openArchive.openEntry(baseEntry).use { apkStream ->
                            PackageUriResolver.readManifestFromApkStream(apkStream)?.let { parsed ->
                                if (resolvedPkg == null) resolvedPkg = parsed.packageName
                                if (resolvedVerName == null) resolvedVerName = parsed.versionName
                                if (resolvedVerCode == null) resolvedVerCode = parsed.versionCode
                            }
                        }
                    }
                }
            }
            if (resolvedAppLabel == null) {
                resolvedAppLabel = AdbPackageInstaller.resolveInstalledAppLabel(appContext, resolvedPkg)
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
                val name = PackageUriResolver.queryDisplayName(context, uri) ?: "split_$index.apk"
                val lower = name.lowercase(Locale.ROOT)
                val isBase = lower == "base.apk" || lower.contains("base-master")
                val shortSplitName = if (isBase) "base_$index.apk" else "s$index.apk"

                val resolvedFile = PackageUriResolver.resolveReadableFileFromUri(context, uri)
                val directSize = resolvedFile?.length()?.takeIf { it > 0L }
                    ?: PackageUriResolver.queryFileSize(context, uri)
                if (directSize > 0L) {
                    onLog("Zero-copy stream ready for $name (${index + 1}/${uris.size}, ${AdbPackageInstaller.formatBytes(directSize)}).")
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
                    val safeFile = File(workDir, "${index}_${PackageUriResolver.sanitizeFileName(name)}")
                    PackageUriResolver.copyUriToFile(context, uri, safeFile)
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
            val meta = first.localFile?.let { PackageUriResolver.readPackageArchiveMetadata(context, it) }
                ?: first.sourceUri?.let { PackageUriResolver.readSingleApkMetadataZeroCopy(context, it, first.localFile) }
            val resolvedLabel = meta?.appLabel
                ?: AdbPackageInstaller.resolveInstalledAppLabel(context, meta?.packageName)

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
}
