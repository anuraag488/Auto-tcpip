package anu.autotcpip.installer

import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import anu.autotcpip.AxmlManifestParser
import anu.autotcpip.ChannelZipSource
import anu.autotcpip.ParsedApkManifest
import anu.autotcpip.ZipArchiveSource
import anu.autotcpip.ZipEntryMeta
import anu.autotcpip.getPackageArchiveInfoCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

internal data class ArchiveMetadata(
    val appLabel: String?,
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?
)

internal object PackageUriResolver {

    const val BUFFER_SIZE = 32 * 1024
    private val UNSAFE_FILENAME_REGEX = Regex("""[^A-Za-z0-9._-]""")

    fun resolveReadableFileFromUri(context: Context, uri: Uri): File? {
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

    fun readSingleApkMetadataZeroCopy(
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

    fun readManifestFromZipArchive(archive: ZipArchiveSource): ParsedApkManifest? {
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

    fun readManifestFromApkStream(apkInputStream: InputStream): ParsedApkManifest? {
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

    fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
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

    fun resolveEntrySize(archive: ZipArchiveSource, entry: ZipEntryMeta): Long {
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

    fun readPackageArchiveMetadata(context: Context, apkFile: File): ArchiveMetadata? {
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

    fun copyUriToFile(context: Context, uri: Uri, dest: File): File {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Unable to open selected file URI.")
        input.use { src ->
            FileOutputStream(dest).use { dst ->
                src.copyTo(dst, BUFFER_SIZE)
            }
        }
        return dest
    }

    fun queryFileSize(context: Context, uri: Uri): Long {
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

    fun queryDisplayName(context: Context, uri: Uri): String? {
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

    fun sanitizeFileName(raw: String): String {
        val clean = raw.substringAfterLast('/').replace(UNSAFE_FILENAME_REGEX, "_")
        return clean.ifBlank { "package.apk" }
    }
}
