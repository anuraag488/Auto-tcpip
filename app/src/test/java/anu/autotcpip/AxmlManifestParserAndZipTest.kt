package anu.autotcpip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AxmlManifestParserAndZipTest {

    @Test
    fun parsesUtf8BinaryAndroidManifestWith64BitVersionCode() {
        val bytes = buildSyntheticAxml(
            useUtf8 = true,
            pkgName = "anu.autotcpip",
            versionName = "1.4.2",
            versionCodeLow = 78,
            versionCodeMajor = 2
        )
        val parsed = AxmlManifestParser.parse(bytes)
        assertNotNull(parsed)
        assertEquals("anu.autotcpip", parsed!!.packageName)
        assertEquals("1.4.2", parsed.versionName)
        assertEquals((2L shl 32) or 78L, parsed.versionCode)
    }

    @Test
    fun parsesUtf16BinaryAndroidManifest() {
        val bytes = buildSyntheticAxml(
            useUtf8 = false,
            pkgName = "dev.clombardo.dnsnet",
            versionName = "1.3.17",
            versionCodeLow = 78,
            versionCodeMajor = null
        )
        val parsed = AxmlManifestParser.parse(bytes)
        assertNotNull(parsed)
        assertEquals("dev.clombardo.dnsnet", parsed!!.packageName)
        assertEquals("1.3.17", parsed.versionName)
        assertEquals(78L, parsed.versionCode)
    }

    @Test
    fun rejectsNonAxmlAndTruncatedData() {
        assertNull(AxmlManifestParser.parse(ByteArray(0)))
        assertNull(AxmlManifestParser.parse("not binary xml".toByteArray()))
    }

    @Test
    fun fileZipSourceReadsStoredAndDeflatedEntries() {
        val tmpZip = File.createTempFile("autotcpip_zip_test_", ".zip")
        try {
            val storedPayload = "hello-stored-entry".toByteArray(Charsets.UTF_8)
            val deflatedPayload = "hello-deflated-entry-".repeat(200).toByteArray(Charsets.UTF_8)

            ZipOutputStream(FileOutputStream(tmpZip)).use { zos ->
                val crc = CRC32().apply { update(storedPayload) }.value
                val stored = ZipEntry("base.apk").apply {
                    method = ZipEntry.STORED
                    size = storedPayload.size.toLong()
                    compressedSize = storedPayload.size.toLong()
                    this.crc = crc
                }
                zos.putNextEntry(stored)
                zos.write(storedPayload)
                zos.closeEntry()

                val deflated = ZipEntry("splits/config.en.apk").apply {
                    method = ZipEntry.DEFLATED
                }
                zos.putNextEntry(deflated)
                zos.write(deflatedPayload)
                zos.closeEntry()
            }

            FileZipSource(tmpZip, "unit-test").use { src ->
                assertEquals(2, src.entries.size)
                val e1 = src.entries.first { it.name == "base.apk" }
                val e2 = src.entries.first { it.name == "splits/config.en.apk" }
                assertArrayEquals(storedPayload, src.openEntry(e1).use { it.readBytes() })
                assertArrayEquals(deflatedPayload, src.openEntry(e2).use { it.readBytes() })
            }
        } finally {
            tmpZip.delete()
        }
    }

    private fun buildSyntheticAxml(
        useUtf8: Boolean,
        pkgName: String,
        versionName: String,
        versionCodeLow: Int,
        versionCodeMajor: Int?
    ): ByteArray {
        val poolStrings = mutableListOf(
            "manifest",
            "package",
            pkgName,
            "versionName",
            versionName,
            "versionCode"
        )
        if (versionCodeMajor != null) {
            poolStrings.add("versionCodeMajor")
        }

        val strData = ByteArrayOutputStream()
        val offsets = IntArray(poolStrings.size)
        for (i in poolStrings.indices) {
            offsets[i] = strData.size()
            val s = poolStrings[i]
            if (useUtf8) {
                val utf8 = s.toByteArray(Charsets.UTF_8)
                strData.write(s.length)
                strData.write(utf8.size)
                strData.write(utf8)
                strData.write(0)
            } else {
                val utf16 = s.toByteArray(Charsets.UTF_16LE)
                val lenBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(s.length.toShort())
                strData.write(lenBuf.array())
                strData.write(utf16)
                strData.write(0)
                strData.write(0)
            }
        }
        while (strData.size() % 4 != 0) strData.write(0)
        val rawStrBytes = strData.toByteArray()

        val spHeaderSize = 28
        val stringsStart = spHeaderSize + poolStrings.size * 4
        val spChunkSize = stringsStart + rawStrBytes.size
        val spBuf = ByteBuffer.allocate(spChunkSize).order(ByteOrder.LITTLE_ENDIAN)
        spBuf.putShort(0x0001) // RES_STRING_POOL_TYPE
        spBuf.putShort(spHeaderSize.toShort())
        spBuf.putInt(spChunkSize)
        spBuf.putInt(poolStrings.size)
        spBuf.putInt(0) // styleCount
        spBuf.putInt(if (useUtf8) (1 shl 8) else 0) // flags
        spBuf.putInt(stringsStart)
        spBuf.putInt(0) // stylesStart
        for (off in offsets) spBuf.putInt(off)
        spBuf.put(rawStrBytes)

        val attrCount = if (versionCodeMajor != null) 4 else 3
        val elemHeaderSize = 16
        val attrExtSize = 20
        val elemChunkSize = elemHeaderSize + attrExtSize + attrCount * 20
        val elemBuf = ByteBuffer.allocate(elemChunkSize).order(ByteOrder.LITTLE_ENDIAN)
        // ResXMLTree_node header (16 bytes)
        elemBuf.putShort(0x0102) // RES_XML_START_ELEMENT_TYPE
        elemBuf.putShort(elemHeaderSize.toShort())
        elemBuf.putInt(elemChunkSize)
        elemBuf.putInt(1) // lineNumber
        elemBuf.putInt(-1) // comment
        // ResXMLTree_attrExt (20 bytes)
        elemBuf.putInt(-1) // ns
        elemBuf.putInt(0) // name = "manifest"
        elemBuf.putShort(attrExtSize.toShort()) // attributeStart
        elemBuf.putShort(20) // attributeSize
        elemBuf.putShort(attrCount.toShort())
        elemBuf.putShort(0) // idIndex
        elemBuf.putShort(0) // classIndex
        elemBuf.putShort(0) // styleIndex

        fun putAttr(nameIdx: Int, rawValIdx: Int, dataType: Int, data: Int) {
            elemBuf.putInt(-1) // ns
            elemBuf.putInt(nameIdx)
            elemBuf.putInt(rawValIdx)
            elemBuf.putShort(8) // Res_value.size
            elemBuf.put(0) // res0
            elemBuf.put(dataType.toByte())
            elemBuf.putInt(data)
        }

        putAttr(nameIdx = 1, rawValIdx = 2, dataType = 0x03, data = 2) // package
        putAttr(nameIdx = 3, rawValIdx = 4, dataType = 0x03, data = 4) // versionName
        putAttr(nameIdx = 5, rawValIdx = -1, dataType = 0x10, data = versionCodeLow) // versionCode
        if (versionCodeMajor != null) {
            putAttr(nameIdx = 6, rawValIdx = -1, dataType = 0x10, data = versionCodeMajor) // versionCodeMajor
        }

        val totalSize = 8 + spChunkSize + elemChunkSize
        val xmlBuf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        xmlBuf.putShort(0x0003) // RES_XML_TYPE
        xmlBuf.putShort(8)
        xmlBuf.putInt(totalSize)
        xmlBuf.put(spBuf.array())
        xmlBuf.put(elemBuf.array())
        return xmlBuf.array()
    }
}
