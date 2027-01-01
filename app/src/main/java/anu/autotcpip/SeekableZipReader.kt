package anu.autotcpip

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipFile

data class ZipEntryMeta(
    val name: String,
    val isDirectory: Boolean,
    val compressionMethod: Int,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val localHeaderOffset: Long
)

interface ZipArchiveSource : Closeable {
    val entries: List<ZipEntryMeta>
    val modeDescription: String
    fun openEntry(entry: ZipEntryMeta): InputStream
}

class FileZipSource(
    file: File,
    override val modeDescription: String
) : ZipArchiveSource {

    private val zipFile = ZipFile(file)

    override val entries: List<ZipEntryMeta>

    init {
        entries = try {
            zipFile.entries().asSequence().map { e ->
                ZipEntryMeta(
                    name = e.name,
                    isDirectory = e.isDirectory,
                    compressionMethod = e.method,
                    compressedSize = e.compressedSize,
                    uncompressedSize = e.size,
                    localHeaderOffset = -1L
                )
            }.toList()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun openEntry(entry: ZipEntryMeta): InputStream {
        val ze = zipFile.getEntry(entry.name)
            ?: throw IOException("ZIP entry not found: ${entry.name}")
        return zipFile.getInputStream(ze)
    }

    override fun close() {
        runCatching { zipFile.close() }
    }
}

/**
 * Zero-copy seekable ZIP reader directly over a ContentResolver ParcelFileDescriptor's FileChannel.
 * Works under Android 11-17 Scoped Storage without MANAGE_EXTERNAL_STORAGE and without copying
 * the archive to cache.
 */
class ChannelZipSource(
    private val pfd: ParcelFileDescriptor,
    override val modeDescription: String
) : ZipArchiveSource {

    private val fis = FileInputStream(pfd.fileDescriptor)
    private val channel: FileChannel = fis.channel
    private val fileSize: Long

    override val entries: List<ZipEntryMeta>

    init {
        try {
            fileSize = channel.size()
            if (fileSize < 22L) {
                throw IOException("File too small to be a ZIP archive ($fileSize bytes).")
            }
            entries = parseCentralDirectory()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun readFullyAt(position: Long, length: Int): ByteArray {
        if (position < 0L || length < 0 || position > fileSize - length) {
            throw IOException("Attempted read past end of archive (pos=$position, len=$length, size=$fileSize).")
        }
        val out = ByteArray(length)
        val bb = ByteBuffer.wrap(out)
        var pos = position
        while (bb.hasRemaining()) {
            val n = channel.read(bb, pos)
            if (n < 0) throw IOException("Unexpected EOF at offset $pos.")
            pos += n
        }
        return out
    }

    private fun parseCentralDirectory(): List<ZipEntryMeta> {
        val searchLen = minOf(fileSize, 65557L).toInt()
        val searchStart = fileSize - searchLen
        val tail = readFullyAt(searchStart, searchLen)
        val tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

        var eocdOffsetInTail = -1
        for (i in searchLen - 22 downTo 0) {
            if (tail[i] == 0x50.toByte() &&
                tail[i + 1] == 0x4B.toByte() &&
                tail[i + 2] == 0x05.toByte() &&
                tail[i + 3] == 0x06.toByte()
            ) {
                val commentLen = tailBuf.getShort(i + 20).toInt() and 0xFFFF
                if (i + 22 + commentLen == searchLen) {
                    eocdOffsetInTail = i
                    break
                }
            }
        }
        if (eocdOffsetInTail < 0) {
            throw IOException("Not a valid ZIP archive (EOCD signature not found).")
        }

        val eocdFileOffset = searchStart + eocdOffsetInTail
        var entryCount = (tailBuf.getShort(eocdOffsetInTail + 10).toInt() and 0xFFFF).toLong()
        var cdSize = tailBuf.getInt(eocdOffsetInTail + 12).toLong() and 0xFFFFFFFFL
        var cdOffset = tailBuf.getInt(eocdOffsetInTail + 16).toLong() and 0xFFFFFFFFL

        // Handle ZIP64 EOCD if present
        if (eocdFileOffset >= 20L &&
            (entryCount == 0xFFFFL || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL)
        ) {
            val locatorBytes = readFullyAt(eocdFileOffset - 20L, 20)
            val locBuf = ByteBuffer.wrap(locatorBytes).order(ByteOrder.LITTLE_ENDIAN)
            if (locBuf.getInt(0) == 0x07064B50) {
                val zip64EocdOffset = locBuf.getLong(8)
                val z64Bytes = readFullyAt(zip64EocdOffset, 56)
                val z64Buf = ByteBuffer.wrap(z64Bytes).order(ByteOrder.LITTLE_ENDIAN)
                if (z64Buf.getInt(0) == 0x06064B50) {
                    entryCount = z64Buf.getLong(32)
                    cdSize = z64Buf.getLong(40)
                    cdOffset = z64Buf.getLong(48)
                }
            }
        }

        if (cdOffset < 0L || cdSize < 0L || cdSize > 64L * 1024L * 1024L || cdOffset > fileSize - cdSize) {
            throw IOException("Invalid ZIP central directory bounds (offset=$cdOffset, size=$cdSize).")
        }

        val cdBytes = readFullyAt(cdOffset, cdSize.toInt())
        val cdBuf = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        val result = ArrayList<ZipEntryMeta>(entryCount.toInt().coerceIn(0, 4096))

        var pos = 0
        while (pos + 46 <= cdBytes.size && result.size.toLong() < entryCount) {
            val sig = cdBuf.getInt(pos)
            if (sig != 0x02014B50) break

            val method = cdBuf.getShort(pos + 10).toInt() and 0xFFFF
            var compSize = cdBuf.getInt(pos + 20).toLong() and 0xFFFFFFFFL
            var uncompSize = cdBuf.getInt(pos + 24).toLong() and 0xFFFFFFFFL
            val nameLen = cdBuf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = cdBuf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = cdBuf.getShort(pos + 32).toInt() and 0xFFFF
            var localOffset = cdBuf.getInt(pos + 42).toLong() and 0xFFFFFFFFL

            val headerEnd = pos + 46 + nameLen + extraLen + commentLen
            if (headerEnd > cdBytes.size) break

            val name = String(cdBytes, pos + 46, nameLen, Charsets.UTF_8)

            // Parse ZIP64 extra field (header ID 0x0001) when 32-bit fields overflow
            if (uncompSize == 0xFFFFFFFFL || compSize == 0xFFFFFFFFL || localOffset == 0xFFFFFFFFL) {
                var exPos = pos + 46 + nameLen
                val exEnd = exPos + extraLen
                while (exPos + 4 <= exEnd) {
                    val tag = cdBuf.getShort(exPos).toInt() and 0xFFFF
                    val sz = cdBuf.getShort(exPos + 2).toInt() and 0xFFFF
                    exPos += 4
                    if (exPos + sz > exEnd) break
                    if (tag == 0x0001) {
                        var fPos = exPos
                        if (uncompSize == 0xFFFFFFFFL && fPos + 8 <= exPos + sz) {
                            uncompSize = cdBuf.getLong(fPos)
                            fPos += 8
                        }
                        if (compSize == 0xFFFFFFFFL && fPos + 8 <= exPos + sz) {
                            compSize = cdBuf.getLong(fPos)
                            fPos += 8
                        }
                        if (localOffset == 0xFFFFFFFFL && fPos + 8 <= exPos + sz) {
                            localOffset = cdBuf.getLong(fPos)
                        }
                        break
                    }
                    exPos += sz
                }
            }

            result.add(
                ZipEntryMeta(
                    name = name,
                    isDirectory = name.endsWith("/"),
                    compressionMethod = method,
                    compressedSize = compSize,
                    uncompressedSize = uncompSize,
                    localHeaderOffset = localOffset
                )
            )
            pos = headerEnd
        }

        return result
    }

    override fun openEntry(entry: ZipEntryMeta): InputStream {
        val lfhBytes = readFullyAt(entry.localHeaderOffset, 30)
        val lfhBuf = ByteBuffer.wrap(lfhBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (lfhBuf.getInt(0) != 0x04034B50) {
            throw IOException("Invalid ZIP local file header for ${entry.name}")
        }
        val localNameLen = lfhBuf.getShort(26).toInt() and 0xFFFF
        val localExtraLen = lfhBuf.getShort(28).toInt() and 0xFFFF
        val dataOffset = entry.localHeaderOffset + 30L + localNameLen + localExtraLen
        if (dataOffset < 0L || entry.compressedSize < 0L || dataOffset > fileSize - entry.compressedSize) {
            throw IOException("Invalid ZIP entry bounds for ${entry.name} (offset=$dataOffset, size=${entry.compressedSize}).")
        }

        return when (entry.compressionMethod) {
            0 -> BoundedChannelInputStream(channel, dataOffset, entry.compressedSize, appendDummyByte = false)
            8 -> {
                val raw = BoundedChannelInputStream(channel, dataOffset, entry.compressedSize, appendDummyByte = true)
                val inflater = Inflater(true)
                try {
                    object : InflaterInputStream(raw, inflater, 16384) {
                        override fun close() {
                            try {
                                super.close()
                            } finally {
                                inflater.end()
                            }
                        }
                    }
                } catch (e: Throwable) {
                    inflater.end()
                    throw e
                }
            }
            else -> throw IOException("Unsupported ZIP compression method ${entry.compressionMethod} for ${entry.name}")
        }
    }

    override fun close() {
        runCatching { fis.close() }
        runCatching { pfd.close() }
    }

    private class BoundedChannelInputStream(
        private val channel: FileChannel,
        startOffset: Long,
        length: Long,
        private val appendDummyByte: Boolean
    ) : InputStream() {

        private var currentPos = startOffset
        private var remaining = length
        private var dummyPending = appendDummyByte
        private val singleByte = ByteArray(1)

        override fun read(): Int {
            val n = read(singleByte, 0, 1)
            return if (n < 0) -1 else (singleByte[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0L) {
                return if (dummyPending) {
                    dummyPending = false
                    b[off] = 0
                    1
                } else {
                    -1
                }
            }
            val toRead = minOf(len.toLong(), remaining).toInt()
            val bb = ByteBuffer.wrap(b, off, toRead)
            val n = channel.read(bb, currentPos)
            if (n < 0) return -1
            currentPos += n
            remaining -= n
            return n
        }
    }
}

data class ParsedApkManifest(
    val packageName: String?,
    val versionName: String?,
    val versionCode: Long?
)

/**
 * Lightweight in-memory Android Binary XML (AXML) parser for reading <manifest> metadata
 * (package, versionName, versionCode) directly from AndroidManifest.xml bytes without writing temp files.
 */
object AxmlManifestParser {
    private const val RES_STRING_POOL_TYPE = 0x0001
    private const val RES_XML_TYPE = 0x0003
    private const val RES_XML_START_ELEMENT_TYPE = 0x0102
    private const val TYPE_STRING = 0x03
    private const val TYPE_INT_DEC = 0x10
    private const val TYPE_INT_HEX = 0x11

    fun parse(bytes: ByteArray): ParsedApkManifest? {
        if (bytes.size < 8) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if ((buf.getShort(0).toInt() and 0xFFFF) != RES_XML_TYPE) return null

        val headerSize = buf.getShort(2).toInt() and 0xFFFF
        var pos = headerSize
        var strings: List<String> = emptyList()

        while (pos + 8 <= bytes.size) {
            val chunkType = buf.getShort(pos).toInt() and 0xFFFF
            val chunkHeaderSize = buf.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(pos + 4)
            if (chunkHeaderSize < 8 || chunkSize < chunkHeaderSize || chunkSize > bytes.size - pos) break

            when (chunkType) {
                RES_STRING_POOL_TYPE -> {
                    strings = parseStringPool(bytes, buf, pos, chunkSize)
                }
                RES_XML_START_ELEMENT_TYPE -> {
                    if (pos + 36 <= bytes.size && strings.isNotEmpty()) {
                        val nameIdx = buf.getInt(pos + 20)
                        val tagName = strings.getOrNull(nameIdx)
                        if (tagName == "manifest") {
                            val attrStart = buf.getShort(pos + 24).toInt() and 0xFFFF
                            val attrSize = (buf.getShort(pos + 26).toInt() and 0xFFFF).coerceAtLeast(20)
                            val attrCount = buf.getShort(pos + 28).toInt() and 0xFFFF

                            var pkg: String? = null
                            var verName: String? = null
                            var verCodeLow: Long? = null
                            var verCodeMajor: Long? = null

                            val attrsBase = pos + chunkHeaderSize + attrStart
                            val chunkEnd = pos + chunkSize
                            if (attrsBase < pos || attrsBase > chunkEnd) break
                            for (i in 0 until attrCount) {
                                val aPos = attrsBase + i * attrSize
                                if (aPos < attrsBase || aPos > chunkEnd - 20) break
                                val aNameIdx = buf.getInt(aPos + 4)
                                val aRawValIdx = buf.getInt(aPos + 8)
                                val aDataType = bytes[aPos + 15].toInt() and 0xFF
                                val aData = buf.getInt(aPos + 16)

                                when (strings.getOrNull(aNameIdx)) {
                                    "package" -> {
                                        pkg = resolveAttrString(strings, aRawValIdx, aDataType, aData)
                                    }
                                    "versionName" -> {
                                        verName = resolveAttrString(strings, aRawValIdx, aDataType, aData)
                                    }
                                    "versionCode" -> {
                                        if (aDataType == TYPE_INT_DEC || aDataType == TYPE_INT_HEX) {
                                            verCodeLow = aData.toLong() and 0xFFFFFFFFL
                                        }
                                    }
                                    "versionCodeMajor" -> {
                                        if (aDataType == TYPE_INT_DEC || aDataType == TYPE_INT_HEX) {
                                            verCodeMajor = aData.toLong() and 0xFFFFFFFFL
                                        }
                                    }
                                }
                            }

                            val fullVersionCode = when {
                                verCodeLow != null && verCodeMajor != null -> (verCodeMajor shl 32) or verCodeLow
                                verCodeLow != null -> verCodeLow
                                else -> null
                            }
                            return ParsedApkManifest(pkg, verName, fullVersionCode)
                        }
                    }
                }
            }
            pos += chunkSize
        }
        return null
    }

    private fun resolveAttrString(
        strings: List<String>,
        rawValIdx: Int,
        dataType: Int,
        data: Int
    ): String? {
        if (rawValIdx >= 0) return strings.getOrNull(rawValIdx)
        if (dataType == TYPE_STRING && data >= 0) return strings.getOrNull(data)
        return null
    }

    private fun parseStringPool(
        bytes: ByteArray,
        buf: ByteBuffer,
        chunkStart: Int,
        chunkSize: Int
    ): List<String> {
        if (chunkStart + 28 > bytes.size) return emptyList()
        val stringCount = buf.getInt(chunkStart + 8)
        val flags = buf.getInt(chunkStart + 16)
        val stringsStart = buf.getInt(chunkStart + 20)
        val isUtf8 = (flags and (1 shl 8)) != 0

        if (stringCount <= 0 || stringCount > 100_000) return emptyList()
        val offsetsBase = chunkStart + 28
        val dataBase = chunkStart + stringsStart
        val chunkEnd = chunkStart + chunkSize

        val result = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            val offsetPos = offsetsBase + i * 4
            if (offsetPos + 4 > chunkEnd) break
            val strOffset = dataBase + buf.getInt(offsetPos)
            if (strOffset < dataBase || strOffset >= chunkEnd) {
                result.add("")
                continue
            }
            val str = if (isUtf8) {
                readUtf8String(bytes, strOffset, chunkEnd)
            } else {
                readUtf16String(bytes, buf, strOffset, chunkEnd)
            }
            result.add(str)
        }
        return result
    }

    private fun readUtf8String(bytes: ByteArray, start: Int, limit: Int): String {
        var p = start
        if (p >= limit) return ""
        // Skip UTF-16 char length (1 or 2 bytes)
        val charLenFirst = bytes[p++].toInt() and 0xFF
        if ((charLenFirst and 0x80) != 0 && p < limit) p++
        if (p >= limit) return ""
        // Read UTF-8 byte length (1 or 2 bytes)
        var byteLen = bytes[p++].toInt() and 0xFF
        if ((byteLen and 0x80) != 0 && p < limit) {
            byteLen = ((byteLen and 0x7F) shl 8) or (bytes[p++].toInt() and 0xFF)
        }
        if (byteLen <= 0 || p + byteLen > limit) return ""
        return String(bytes, p, byteLen, Charsets.UTF_8)
    }

    private fun readUtf16String(bytes: ByteArray, buf: ByteBuffer, start: Int, limit: Int): String {
        var p = start
        if (p + 2 > limit) return ""
        var charLen = buf.getShort(p).toInt() and 0xFFFF
        p += 2
        if ((charLen and 0x8000) != 0 && p + 2 <= limit) {
            charLen = ((charLen and 0x7FFF) shl 16) or (buf.getShort(p).toInt() and 0xFFFF)
            p += 2
        }
        val byteLen = charLen * 2
        if (byteLen <= 0 || p + byteLen > limit) return ""
        return String(bytes, p, byteLen, Charsets.UTF_16LE)
    }
}
