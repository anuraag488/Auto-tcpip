package anu.autotcpip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class BundleToolTocParserTest {

    @Test
    fun parseAndSelectMultiVariantBundleForModernDevice() {
        val tocBytes = buildMultiVariantTocBytes()
        val parsed = BundleToolTocParser.parse(tocBytes)
        assertNotNull(parsed)
        assertEquals("dev.clombardo.dnsnet", parsed!!.packageName)
        assertEquals(3, parsed.variants.size)

        val selection = BundleToolTocParser.selectForSpec(
            toc = parsed,
            deviceSdk = 35,
            deviceAbis = listOf("arm64-v8a", "armeabi-v7a"),
            deviceDpi = 480,
            deviceLangs = setOf("en", "hi")
        )
        assertNotNull(selection)
        assertEquals("dev.clombardo.dnsnet", selection!!.packageName)
        assertTrue(selection.variantSummary.contains("#3 of 3"))
        assertTrue(selection.variantSummary.contains("SDK 30+"))

        val paths = selection.filteredVariantApks.map { it.path }
        assertEquals(
            listOf(
                "splits/base-master_3.apk",
                "splits/base-arm64_v8a_3.apk",
                "splits/base-xxhdpi_3.apk",
                "splits/base-en_3.apk",
                "splits/base-hi_3.apk"
            ),
            paths
        )
        // Master split must be ordered first
        assertTrue(selection.filteredVariantApks.first().isMasterSplit)
        // Instant and on-demand modules must be excluded even from allVariantApks
        val allPaths = selection.allVariantApks.map { it.path }
        assertTrue(allPaths.none { it.contains("instant") || it.contains("ondemand") })
    }

    @Test
    fun selectsMiddleVariantForOlderSdkAndDifferentAbiDpiLang() {
        val parsed = BundleToolTocParser.parse(buildMultiVariantTocBytes())!!
        val selection = BundleToolTocParser.selectForSpec(
            toc = parsed,
            deviceSdk = 26,
            deviceAbis = listOf("armeabi-v7a"),
            deviceDpi = 240,
            deviceLangs = setOf("fr")
        )
        assertNotNull(selection)
        assertTrue(selection!!.variantSummary.contains("#2 of 3"))
        assertTrue(selection.variantSummary.contains("SDK 24+"))

        val paths = selection.filteredVariantApks.map { it.path }
        assertEquals(
            listOf(
                "splits/base-master_2.apk",
                "splits/base-armeabi_v7a_2.apk",
                "splits/base-hdpi_2.apk",
                "splits/base-fr_2.apk"
            ),
            paths
        )
    }

    @Test
    fun handlesLegacyIndonesianLanguageAlias() {
        val variant = protoMessage {
            writeBytes(1, variantTargetingSdk(21, emptyList()))
            writeBytes(
                2,
                apkSet(
                    moduleName = "base",
                    deliveryType = 1,
                    isInstant = false,
                    apks = listOf(
                        splitApk("splits/base-master.apk", isMaster = true),
                        splitApk("splits/base-in.apk", isMaster = false, targeting = apkTargetingLang("in")),
                        splitApk("splits/base-fr.apk", isMaster = false, targeting = apkTargetingLang("fr"))
                    )
                )
            )
            writeVarint(3, 0)
        }
        val tocBytes = protoMessage {
            writeBytes(1, variant)
            writeString(4, "com.example.alias")
        }

        val parsed = BundleToolTocParser.parse(tocBytes)!!
        val selection = BundleToolTocParser.selectForSpec(
            toc = parsed,
            deviceSdk = 34,
            deviceAbis = listOf("arm64-v8a"),
            deviceDpi = 480,
            deviceLangs = setOf("id")
        )!!
        assertEquals(
            listOf("splits/base-master.apk", "splits/base-in.apk"),
            selection.filteredVariantApks.map { it.path }
        )
    }

    @Test
    fun returnsNullForEmptyOrTruncatedBytes() {
        assertNull(BundleToolTocParser.parse(ByteArray(0)))
        assertNull(BundleToolTocParser.parse(byteArrayOf(0x0A, 0x7F, 0x01, 0x02)))
    }

    // ---- Protobuf wire builders matching bundletool commands.proto / targeting.proto ----

    private fun buildMultiVariantTocBytes(): ByteArray {
        val v0 = buildVariant(variantNumber = 0, suffix = "", minSdk = 21, altSdks = listOf(24, 30))
        val v1 = buildVariant(variantNumber = 1, suffix = "_2", minSdk = 24, altSdks = listOf(21, 30))
        val v2 = buildVariant(variantNumber = 2, suffix = "_3", minSdk = 30, altSdks = listOf(21, 24))

        return protoMessage {
            writeBytes(1, v0)
            writeBytes(1, v1)
            writeBytes(1, v2)
            writeString(4, "dev.clombardo.dnsnet")
        }
    }

    private fun buildVariant(variantNumber: Int, suffix: String, minSdk: Int, altSdks: List<Int>): ByteArray {
        val baseSet = apkSet(
            moduleName = "base",
            deliveryType = 1,
            isInstant = false,
            apks = listOf(
                splitApk("splits/base-master$suffix.apk", isMaster = true),
                splitApk("splits/base-arm64_v8a$suffix.apk", false, apkTargetingAbi(3, listOf(2, 5))),
                splitApk("splits/base-armeabi_v7a$suffix.apk", false, apkTargetingAbi(2, listOf(3, 5))),
                splitApk("splits/base-x86_64$suffix.apk", false, apkTargetingAbi(5, listOf(2, 3))),
                splitApk("splits/base-hdpi$suffix.apk", false, apkTargetingDpi(5, listOf(7, 8))),
                splitApk("splits/base-xxhdpi$suffix.apk", false, apkTargetingDpi(7, listOf(5, 8))),
                splitApk("splits/base-xxxhdpi$suffix.apk", false, apkTargetingDpi(8, listOf(5, 7))),
                splitApk("splits/base-en$suffix.apk", false, apkTargetingLang("en")),
                splitApk("splits/base-hi$suffix.apk", false, apkTargetingLang("hi")),
                splitApk("splits/base-fr$suffix.apk", false, apkTargetingLang("fr"))
            )
        )
        val instantSet = apkSet(
            moduleName = "instant_feature",
            deliveryType = 1,
            isInstant = true,
            apks = listOf(splitApk("splits/instant$suffix.apk", isMaster = false))
        )
        val onDemandSet = apkSet(
            moduleName = "ondemand_feature",
            deliveryType = 2,
            isInstant = false,
            apks = listOf(splitApk("splits/ondemand$suffix.apk", isMaster = false))
        )
        return protoMessage {
            writeBytes(1, variantTargetingSdk(minSdk, altSdks))
            writeBytes(2, baseSet)
            writeBytes(2, instantSet)
            writeBytes(2, onDemandSet)
            writeVarint(3, variantNumber.toLong())
        }
    }

    private fun apkSet(
        moduleName: String,
        deliveryType: Int,
        isInstant: Boolean,
        apks: List<ByteArray>
    ): ByteArray = protoMessage {
        writeBytes(
            1,
            protoMessage {
                writeString(1, moduleName)
                writeVarint(3, deliveryType.toLong())
                if (isInstant) writeVarint(4, 1L)
            }
        )
        for (apk in apks) writeBytes(2, apk)
    }

    private fun splitApk(path: String, isMaster: Boolean, targeting: ByteArray? = null): ByteArray = protoMessage {
        if (targeting != null) writeBytes(1, targeting)
        writeString(2, path)
        writeBytes(
            3,
            protoMessage {
                if (isMaster) writeVarint(2, 1L)
            }
        )
    }

    private fun variantTargetingSdk(minSdk: Int, alts: List<Int>): ByteArray = protoMessage {
        writeBytes(
            1,
            protoMessage {
                writeBytes(1, sdkVersion(minSdk))
                for (alt in alts) writeBytes(2, sdkVersion(alt))
            }
        )
    }

    private fun sdkVersion(min: Int): ByteArray = protoMessage {
        writeBytes(1, protoMessage { writeVarint(1, min.toLong()) })
    }

    private fun apkTargetingAbi(alias: Int, alts: List<Int>): ByteArray = protoMessage {
        writeBytes(
            1,
            protoMessage {
                writeBytes(1, protoMessage { writeVarint(1, alias.toLong()) })
                for (alt in alts) writeBytes(2, protoMessage { writeVarint(1, alt.toLong()) })
            }
        )
    }

    private fun apkTargetingDpi(alias: Int, alts: List<Int>): ByteArray = protoMessage {
        writeBytes(
            4,
            protoMessage {
                writeBytes(1, protoMessage { writeVarint(1, alias.toLong()) })
                for (alt in alts) writeBytes(2, protoMessage { writeVarint(1, alt.toLong()) })
            }
        )
    }

    private fun apkTargetingLang(code: String): ByteArray = protoMessage {
        writeBytes(3, protoMessage { writeString(1, code) })
    }

    private class ProtoBuilder {
        private val out = ByteArrayOutputStream()

        fun writeVarint(field: Int, value: Long) {
            writeRawVarint(((field shl 3) or 0).toLong())
            writeRawVarint(value)
        }

        fun writeBytes(field: Int, payload: ByteArray) {
            writeRawVarint(((field shl 3) or 2).toLong())
            writeRawVarint(payload.size.toLong())
            out.write(payload)
        }

        fun writeString(field: Int, value: String) = writeBytes(field, value.toByteArray(Charsets.UTF_8))

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeRawVarint(v: Long) {
            var cur = v
            while (true) {
                val low = (cur and 0x7FL).toInt()
                cur = cur ushr 7
                if (cur != 0L) {
                    out.write(low or 0x80)
                } else {
                    out.write(low)
                    break
                }
            }
        }
    }

    private fun protoMessage(block: ProtoBuilder.() -> Unit): ByteArray =
        ProtoBuilder().apply(block).toByteArray()
}
