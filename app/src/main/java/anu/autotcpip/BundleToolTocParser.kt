package anu.autotcpip

import android.content.Context
import android.os.Build
import android.util.Log
import java.util.Locale
import kotlin.math.abs

data class TocSdkVersionTargeting(
    val values: List<Int>,
    val alternatives: List<Int>
)

data class TocAbiTargeting(
    val values: List<String>,
    val alternatives: List<String>
)

data class TocMultiAbiTargeting(
    val values: List<List<String>>,
    val alternatives: List<List<String>>
)

data class TocScreenDensityTargeting(
    val values: List<Int>,
    val alternatives: List<Int>
)

data class TocLanguageTargeting(
    val values: List<String>,
    val alternatives: List<String>
)

data class TocVariantTargeting(
    val sdk: TocSdkVersionTargeting? = null,
    val abi: TocAbiTargeting? = null,
    val multiAbi: TocMultiAbiTargeting? = null,
    val density: TocScreenDensityTargeting? = null,
    val requiresSdkRuntime: Boolean = false
)

data class TocApkTargeting(
    val abi: TocAbiTargeting? = null,
    val multiAbi: TocMultiAbiTargeting? = null,
    val density: TocScreenDensityTargeting? = null,
    val language: TocLanguageTargeting? = null,
    val sdk: TocSdkVersionTargeting? = null
)

data class TocApkDescription(
    val path: String,
    val targeting: TocApkTargeting,
    val isMasterSplit: Boolean,
    val isSplitApk: Boolean,
    val isInstantOrArchived: Boolean
)

data class TocModuleMetadata(
    val name: String,
    val isInstant: Boolean,
    val deliveryType: Int, // 0=UNKNOWN, 1=INSTALL_TIME, 2=ON_DEMAND, 3=FAST_FOLLOW
    val onDemandDeprecated: Boolean = false
)

data class TocApkSet(
    val moduleMetadata: TocModuleMetadata,
    val apkDescriptions: List<TocApkDescription>
)

data class TocVariant(
    val variantNumber: Int,
    val targeting: TocVariantTargeting,
    val apkSets: List<TocApkSet>
)

data class TocBuildApksResult(
    val packageName: String?,
    val variants: List<TocVariant>
)

data class TocSelectedApk(
    val path: String,
    val isMasterSplit: Boolean
)

data class TocSelectionResult(
    val packageName: String?,
    val variantSummary: String,
    val allVariantApks: List<TocSelectedApk>,
    val filteredVariantApks: List<TocSelectedApk>
)

object BundleToolTocParser {

    private const val TAG = "BundleToolTocParser"
    private const val DELIVERY_UNKNOWN = 0
    private const val DELIVERY_INSTALL_TIME = 1
    private const val SDK_UPSIDE_DOWN_CAKE = 34

    fun parse(bytes: ByteArray): TocBuildApksResult? {
        if (bytes.isEmpty()) return null
        return runCatching {
            val reader = ProtoWireReader(bytes)
            var packageName: String? = null
            val variants = ArrayList<TocVariant>()

            while (!reader.isAtEnd()) {
                val tag = reader.readVarint()
                val fieldNumber = (tag ushr 3).toInt()
                val wireType = (tag and 0x7L).toInt()
                when (fieldNumber) {
                    1 -> if (wireType == 2) {
                        variants.add(parseVariant(reader.readBytes()))
                    } else {
                        reader.skipField(wireType)
                    }
                    4 -> if (wireType == 2) {
                        packageName = reader.readString().takeIf { it.isNotBlank() }
                    } else {
                        reader.skipField(wireType)
                    }
                    else -> reader.skipField(wireType)
                }
            }

            if (variants.isEmpty()) null else TocBuildApksResult(packageName, variants)
        }.onFailure { err ->
            runCatching { Log.w(TAG, "Failed parsing bundletool toc.pb: ${err.message}") }
        }.getOrNull()
    }

    fun selectForDevice(context: Context, toc: TocBuildApksResult): TocSelectionResult? {
        return selectForSpec(
            toc = toc,
            deviceSdk = Build.VERSION.SDK_INT,
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
            deviceDpi = context.resources.displayMetrics.densityDpi,
            deviceLangs = getDeviceLanguages(context)
        )
    }

    internal fun selectForSpec(
        toc: TocBuildApksResult,
        deviceSdk: Int,
        deviceAbis: List<String>,
        deviceDpi: Int,
        deviceLangs: Set<String>
    ): TocSelectionResult? {
        if (toc.variants.isEmpty()) return null

        val normalizedAbis = deviceAbis.map { it.lowercase(Locale.ROOT) }
        val normalizedLangs = HashSet<String>().apply {
            for (lang in deviceLangs) {
                val clean = normalizeLang(lang)
                if (clean.isNotEmpty()) addWithAliases(this, clean)
            }
        }

        val eligibleVariants = toc.variants.filter { variant ->
            extractInstallableApks(variant).isNotEmpty()
        }
        val pool = eligibleVariants.ifEmpty { toc.variants }

        val matchingVariants = pool.filter { variant ->
            matchesVariantTargeting(variant.targeting, deviceSdk, normalizedAbis, deviceDpi)
        }

        val chosen = if (matchingVariants.isNotEmpty()) {
            matchingVariants.maxWithOrNull(
                compareBy<TocVariant> { hasSplitApk(it) }
                    .thenBy { !it.targeting.requiresSdkRuntime }
                    .thenBy { it.targeting.sdk?.values?.maxOrNull() ?: 0 }
                    .thenBy { it.variantNumber }
            ) ?: return null
        } else {
            pool.maxWithOrNull(
                compareBy<TocVariant> {
                    val minSdk = it.targeting.sdk?.values?.minOrNull() ?: 1
                    minSdk <= deviceSdk
                }
                    .thenBy { hasSplitApk(it) }
                    .thenBy { !it.targeting.requiresSdkRuntime }
                    .thenBy { matchesAbiTargeting(it.targeting.abi, normalizedAbis) }
                    .thenBy { matchesMultiAbiTargeting(it.targeting.multiAbi, normalizedAbis) }
                    .thenBy { it.targeting.sdk?.values?.maxOrNull() ?: 0 }
                    .thenBy { it.variantNumber }
            ) ?: return null
        }

        val installableDescriptions = extractInstallableApks(chosen)
        if (installableDescriptions.isEmpty()) return null

        val allLangsInVariant = installableDescriptions
            .flatMap { it.targeting.language?.values.orEmpty() }
            .map { normalizeLang(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        val effectiveLangs = if (allLangsInVariant.any { it in normalizedLangs }) {
            normalizedLangs
        } else if ("en" in allLangsInVariant) {
            setOf("en")
        } else {
            normalizedLangs + "en"
        }

        val filteredDescriptions = installableDescriptions.filter { desc ->
            matchesApkTargeting(desc.targeting, deviceSdk, normalizedAbis, deviceDpi, effectiveLangs)
        }.ifEmpty { installableDescriptions }

        val allOrdered = installableDescriptions
            .sortedByDescending { it.isMasterSplit }
            .distinctBy { it.path }
            .map { TocSelectedApk(it.path, it.isMasterSplit) }

        val filteredOrdered = filteredDescriptions
            .sortedByDescending { it.isMasterSplit }
            .distinctBy { it.path }
            .map { TocSelectedApk(it.path, it.isMasterSplit) }

        val sdkLabel = chosen.targeting.sdk?.values?.minOrNull()?.let { "SDK $it+" } ?: "Universal SDK"
        val abiLabel = chosen.targeting.abi?.values?.firstOrNull()
            ?: chosen.targeting.multiAbi?.values?.firstOrNull()?.joinToString("/")
        val summary = buildString {
            append("#${chosen.variantNumber + 1} of ${toc.variants.size} ($sdkLabel")
            if (!abiLabel.isNullOrBlank()) append(", $abiLabel")
            append(")")
        }

        return TocSelectionResult(
            packageName = toc.packageName,
            variantSummary = summary,
            allVariantApks = allOrdered,
            filteredVariantApks = filteredOrdered
        )
    }

    private fun extractInstallableApks(variant: TocVariant): List<TocApkDescription> {
        val result = ArrayList<TocApkDescription>()
        for (apkSet in variant.apkSets) {
            val meta = apkSet.moduleMetadata
            if (meta.isInstant) continue
            if (meta.deliveryType != DELIVERY_UNKNOWN && meta.deliveryType != DELIVERY_INSTALL_TIME) {
                continue
            }
            if (meta.deliveryType == DELIVERY_UNKNOWN && meta.onDemandDeprecated) {
                continue
            }
            for (desc in apkSet.apkDescriptions) {
                if (desc.path.isBlank() || desc.isInstantOrArchived) continue
                result.add(desc)
            }
        }
        return result
    }

    private fun hasSplitApk(variant: TocVariant): Boolean {
        return extractInstallableApks(variant).any { it.isSplitApk }
    }

    private fun matchesVariantTargeting(
        t: TocVariantTargeting,
        deviceSdk: Int,
        deviceAbis: List<String>,
        deviceDpi: Int
    ): Boolean {
        if (t.requiresSdkRuntime && deviceSdk < SDK_UPSIDE_DOWN_CAKE) {
            return false
        }
        if (!matchesSdkTargeting(t.sdk, deviceSdk)) return false
        if (!matchesAbiTargeting(t.abi, deviceAbis)) return false
        if (!matchesMultiAbiTargeting(t.multiAbi, deviceAbis)) return false
        if (!matchesDensityTargeting(t.density, deviceDpi)) return false
        return true
    }

    private fun matchesApkTargeting(
        t: TocApkTargeting,
        deviceSdk: Int,
        deviceAbis: List<String>,
        deviceDpi: Int,
        deviceLangs: Set<String>
    ): Boolean {
        if (!matchesSdkTargeting(t.sdk, deviceSdk)) return false
        if (!matchesAbiTargeting(t.abi, deviceAbis)) return false
        if (!matchesMultiAbiTargeting(t.multiAbi, deviceAbis)) return false
        if (!matchesDensityTargeting(t.density, deviceDpi)) return false
        if (!matchesLanguageTargeting(t.language, deviceLangs)) return false
        return true
    }

    private fun matchesSdkTargeting(sdk: TocSdkVersionTargeting?, deviceSdk: Int): Boolean {
        if (sdk == null) return true
        if (sdk.values.isEmpty()) {
            return sdk.alternatives.none { it <= deviceSdk }
        }
        val minRequired = sdk.values.minOrNull() ?: 1
        if (deviceSdk < minRequired) return false
        return sdk.alternatives.none { alt -> alt in (minRequired + 1)..deviceSdk }
    }

    private fun matchesAbiTargeting(abi: TocAbiTargeting?, deviceAbis: List<String>): Boolean {
        if (abi == null) return true
        val bestAltRank = abi.alternatives
            .map { deviceAbis.indexOf(it.lowercase(Locale.ROOT)) }
            .filter { it >= 0 }
            .minOrNull()

        if (abi.values.isEmpty()) {
            return bestAltRank == null
        }

        val bestValRank = abi.values
            .map { deviceAbis.indexOf(it.lowercase(Locale.ROOT)) }
            .filter { it >= 0 }
            .minOrNull() ?: return false

        return bestAltRank == null || bestValRank < bestAltRank
    }

    private fun matchesMultiAbiTargeting(multi: TocMultiAbiTargeting?, deviceAbis: List<String>): Boolean {
        if (multi == null) return true
        fun score(abiGroup: List<String>): Int {
            val matchedRanks = abiGroup.map { deviceAbis.indexOf(it.lowercase(Locale.ROOT)) }.filter { it >= 0 }
            if (matchedRanks.isEmpty()) return -1
            val bestRank = matchedRanks.minOrNull() ?: return -1
            return (100 - bestRank) * 100 + matchedRanks.size
        }

        val bestAltScore = multi.alternatives.maxOfOrNull { score(it) } ?: -1
        if (multi.values.isEmpty()) return bestAltScore < 0

        val bestValScore = multi.values.maxOfOrNull { score(it) } ?: -1
        if (bestValScore < 0) return false
        return bestValScore >= bestAltScore
    }

    private fun matchesDensityTargeting(density: TocScreenDensityTargeting?, deviceDpi: Int): Boolean {
        if (density == null) return true
        val validVals = density.values.filter { it > 0 }
        val validAlts = density.alternatives.filter { it > 0 }
        if (validVals.isEmpty()) return true
        if (validAlts.isEmpty()) return true

        fun distanceKey(dpi: Int): Long {
            val diff = abs(dpi - deviceDpi).toLong()
            val tieBreaker = if (dpi >= deviceDpi) 0L else 1L
            return (diff shl 1) + tieBreaker
        }

        val bestVal = validVals.minOf { distanceKey(it) }
        val bestAlt = validAlts.minOf { distanceKey(it) }
        return bestVal <= bestAlt
    }

    private fun matchesLanguageTargeting(lang: TocLanguageTargeting?, deviceLangs: Set<String>): Boolean {
        if (lang == null) return true
        val vals = lang.values.map { normalizeLang(it) }.filter { it.isNotEmpty() }
        val alts = lang.alternatives.map { normalizeLang(it) }.filter { it.isNotEmpty() }
        if (vals.isEmpty()) {
            return alts.none { it in deviceLangs }
        }
        return vals.any { it in deviceLangs }
    }

    private fun normalizeLang(raw: String): String {
        return raw.trim().lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
    }

    internal fun getDeviceLanguages(context: Context): Set<String> {
        val langs = HashSet<String>()
        langs.add("en")
        val locales = context.resources.configuration.locales
        for (i in 0 until locales.size()) {
            val code = locales.get(i)?.language?.lowercase(Locale.ROOT).orEmpty()
            if (code.isNotEmpty()) addWithAliases(langs, code)
        }
        val def = Locale.getDefault().language.lowercase(Locale.ROOT)
        if (def.isNotEmpty()) addWithAliases(langs, def)
        return langs
    }

    private fun addWithAliases(target: MutableSet<String>, lang: String) {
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

    // ---- Protobuf message decoders ----

    private fun parseVariant(bytes: ByteArray): TocVariant {
        val r = ProtoWireReader(bytes)
        var targeting = TocVariantTargeting()
        val apkSets = ArrayList<TocApkSet>()
        var variantNumber = 0

        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) targeting = parseVariantTargeting(r.readBytes()) else r.skipField(wire)
                2 -> if (wire == 2) apkSets.add(parseApkSet(r.readBytes())) else r.skipField(wire)
                3 -> if (wire == 0) variantNumber = r.readVarint().toInt() else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocVariant(variantNumber, targeting, apkSets)
    }

    private fun parseApkSet(bytes: ByteArray): TocApkSet {
        val r = ProtoWireReader(bytes)
        var meta = TocModuleMetadata(name = "base", isInstant = false, deliveryType = DELIVERY_UNKNOWN)
        val descs = ArrayList<TocApkDescription>()

        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) meta = parseModuleMetadata(r.readBytes()) else r.skipField(wire)
                2 -> if (wire == 2) descs.add(parseApkDescription(r.readBytes())) else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocApkSet(meta, descs)
    }

    private fun parseModuleMetadata(bytes: ByteArray): TocModuleMetadata {
        val r = ProtoWireReader(bytes)
        var name = "base"
        var onDemandDeprecated = false
        var deliveryType = DELIVERY_UNKNOWN
        var isInstant = false

        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) name = r.readString() else r.skipField(wire)
                2 -> if (wire == 0) onDemandDeprecated = r.readVarint() != 0L else r.skipField(wire)
                3 -> if (wire == 0) deliveryType = r.readVarint().toInt() else r.skipField(wire)
                4 -> if (wire == 0) isInstant = r.readVarint() != 0L else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocModuleMetadata(name, isInstant, deliveryType, onDemandDeprecated)
    }

    private fun parseApkDescription(bytes: ByteArray): TocApkDescription {
        val r = ProtoWireReader(bytes)
        var targeting = TocApkTargeting()
        var path = ""
        var isMasterSplit = false
        var isSplitApk = false
        var isInstantOrArchived = false

        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) targeting = parseApkTargeting(r.readBytes()) else r.skipField(wire)
                2 -> if (wire == 2) path = r.readString().trimStart('/') else r.skipField(wire)
                3 -> if (wire == 2) {
                    isSplitApk = true
                    isMasterSplit = parseSplitApkIsMaster(r.readBytes())
                } else {
                    r.skipField(wire)
                }
                4 -> {
                    isMasterSplit = true
                    r.skipField(wire)
                }
                5, 7, 8, 9 -> {
                    isInstantOrArchived = true
                    r.skipField(wire)
                }
                else -> r.skipField(wire)
            }
        }
        return TocApkDescription(
            path = path,
            targeting = targeting,
            isMasterSplit = isMasterSplit,
            isSplitApk = isSplitApk,
            isInstantOrArchived = isInstantOrArchived
        )
    }

    private fun parseSplitApkIsMaster(bytes: ByteArray): Boolean {
        val r = ProtoWireReader(bytes)
        var isMaster = false
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 2 && wire == 0) {
                isMaster = r.readVarint() != 0L
            } else {
                r.skipField(wire)
            }
        }
        return isMaster
    }

    private fun parseVariantTargeting(bytes: ByteArray): TocVariantTargeting {
        val r = ProtoWireReader(bytes)
        var sdk: TocSdkVersionTargeting? = null
        var abi: TocAbiTargeting? = null
        var density: TocScreenDensityTargeting? = null
        var multiAbi: TocMultiAbiTargeting? = null
        var requiresSdkRuntime = false

        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) sdk = parseSdkVersionTargeting(r.readBytes()) else r.skipField(wire)
                2 -> if (wire == 2) abi = parseAbiTargeting(r.readBytes()) else r.skipField(wire)
                3 -> if (wire == 2) density = parseScreenDensityTargeting(r.readBytes()) else r.skipField(wire)
                4 -> if (wire == 2) multiAbi = parseMultiAbiTargeting(r.readBytes()) else r.skipField(wire)
                6 -> if (wire == 2) requiresSdkRuntime = parseSdkRuntimeTargeting(r.readBytes()) else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocVariantTargeting(sdk, abi, multiAbi, density, requiresSdkRuntime)
    }

    private fun parseApkTargeting(bytes: ByteArray): TocApkTargeting {
        val r = ProtoWireReader(bytes)
        var abi: TocAbiTargeting? = null
        var language: TocLanguageTargeting? = null
        var density: TocScreenDensityTargeting? = null
        var sdk: TocSdkVersionTargeting? = null
        var multiAbi: TocMultiAbiTargeting? = null

        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) abi = parseAbiTargeting(r.readBytes()) else r.skipField(wire)
                3 -> if (wire == 2) language = parseLanguageTargeting(r.readBytes()) else r.skipField(wire)
                4 -> if (wire == 2) density = parseScreenDensityTargeting(r.readBytes()) else r.skipField(wire)
                5 -> if (wire == 2) sdk = parseSdkVersionTargeting(r.readBytes()) else r.skipField(wire)
                7 -> if (wire == 2) multiAbi = parseMultiAbiTargeting(r.readBytes()) else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocApkTargeting(abi, multiAbi, density, language, sdk)
    }

    private fun parseSdkRuntimeTargeting(bytes: ByteArray): Boolean {
        val r = ProtoWireReader(bytes)
        var req = false
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 0) req = r.readVarint() != 0L else r.skipField(wire)
        }
        return req
    }

    private fun parseSdkVersionTargeting(bytes: ByteArray): TocSdkVersionTargeting {
        val r = ProtoWireReader(bytes)
        val vals = ArrayList<Int>()
        val alts = ArrayList<Int>()
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) parseSdkVersionMin(r.readBytes())?.let { vals.add(it) } else r.skipField(wire)
                2 -> if (wire == 2) parseSdkVersionMin(r.readBytes())?.let { alts.add(it) } else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocSdkVersionTargeting(vals, alts)
    }

    private fun parseSdkVersionMin(bytes: ByteArray): Int? {
        val r = ProtoWireReader(bytes)
        var minVal: Int? = null
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 2) {
                minVal = parseInt32Value(r.readBytes())
            } else {
                r.skipField(wire)
            }
        }
        return minVal
    }

    private fun parseInt32Value(bytes: ByteArray): Int {
        val r = ProtoWireReader(bytes)
        var value = 0
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 0) value = r.readVarint().toInt() else r.skipField(wire)
        }
        return value
    }

    private fun parseAbiTargeting(bytes: ByteArray): TocAbiTargeting {
        val r = ProtoWireReader(bytes)
        val vals = ArrayList<String>()
        val alts = ArrayList<String>()
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) parseAbi(r.readBytes())?.let { vals.add(it) } else r.skipField(wire)
                2 -> if (wire == 2) parseAbi(r.readBytes())?.let { alts.add(it) } else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocAbiTargeting(vals, alts)
    }

    private fun parseMultiAbiTargeting(bytes: ByteArray): TocMultiAbiTargeting {
        val r = ProtoWireReader(bytes)
        val vals = ArrayList<List<String>>()
        val alts = ArrayList<List<String>>()
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) vals.add(parseMultiAbi(r.readBytes())) else r.skipField(wire)
                2 -> if (wire == 2) alts.add(parseMultiAbi(r.readBytes())) else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocMultiAbiTargeting(vals, alts)
    }

    private fun parseMultiAbi(bytes: ByteArray): List<String> {
        val r = ProtoWireReader(bytes)
        val abis = ArrayList<String>()
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 2) parseAbi(r.readBytes())?.let { abis.add(it) } else r.skipField(wire)
        }
        return abis
    }

    private fun parseAbi(bytes: ByteArray): String? {
        val r = ProtoWireReader(bytes)
        var alias = 0
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 0) alias = r.readVarint().toInt() else r.skipField(wire)
        }
        return when (alias) {
            1 -> "armeabi"
            2 -> "armeabi-v7a"
            3 -> "arm64-v8a"
            4 -> "x86"
            5 -> "x86_64"
            6 -> "mips"
            7 -> "mips64"
            8 -> "riscv64"
            else -> null
        }
    }

    private fun parseScreenDensityTargeting(bytes: ByteArray): TocScreenDensityTargeting {
        val r = ProtoWireReader(bytes)
        val vals = ArrayList<Int>()
        val alts = ArrayList<Int>()
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) parseScreenDensity(r.readBytes())?.let { vals.add(it) } else r.skipField(wire)
                2 -> if (wire == 2) parseScreenDensity(r.readBytes())?.let { alts.add(it) } else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocScreenDensityTargeting(vals, alts)
    }

    private fun parseScreenDensity(bytes: ByteArray): Int? {
        val r = ProtoWireReader(bytes)
        var alias = 0
        var dpi = 0
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 0) alias = r.readVarint().toInt() else r.skipField(wire)
                2 -> if (wire == 0) dpi = r.readVarint().toInt() else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        if (dpi > 0) return dpi
        return when (alias) {
            1 -> 0   // NODPI
            2 -> 120 // LDPI
            3 -> 160 // MDPI
            4 -> 213 // TVDPI
            5 -> 240 // HDPI
            6 -> 320 // XHDPI
            7 -> 480 // XXHDPI
            8 -> 640 // XXXHDPI
            else -> null
        }
    }

    private fun parseLanguageTargeting(bytes: ByteArray): TocLanguageTargeting {
        val r = ProtoWireReader(bytes)
        val vals = ArrayList<String>()
        val alts = ArrayList<String>()
        while (!r.isAtEnd()) {
            val tag = r.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when (field) {
                1 -> if (wire == 2) vals.add(r.readString()) else r.skipField(wire)
                2 -> if (wire == 2) alts.add(r.readString()) else r.skipField(wire)
                else -> r.skipField(wire)
            }
        }
        return TocLanguageTargeting(vals, alts)
    }

    private class ProtoWireReader(private val data: ByteArray) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= data.size

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("Malformed varint at offset $pos")
        }

        fun readBytes(): ByteArray {
            val rawLen = readVarint()
            val remaining = (data.size - pos).toLong()
            if (rawLen < 0L || rawLen > remaining) {
                throw IllegalArgumentException("Invalid length-delimited field ($rawLen) at offset $pos")
            }
            val len = rawLen.toInt()
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun readString(): String = String(readBytes(), Charsets.UTF_8)

        fun skipField(wireType: Int, depth: Int = 0) {
            if (depth > 32) {
                throw IllegalArgumentException("Protobuf nesting depth exceeded")
            }
            when (wireType) {
                0 -> readVarint()
                1 -> pos = (pos + 8).coerceAtMost(data.size)
                2 -> {
                    val rawLen = readVarint()
                    val remaining = (data.size - pos).toLong()
                    if (rawLen < 0L || rawLen > remaining) {
                        throw IllegalArgumentException("Invalid skip length $rawLen")
                    }
                    pos += rawLen.toInt()
                }
                3 -> {
                    while (!isAtEnd()) {
                        val t = readVarint()
                        val wt = (t and 0x7L).toInt()
                        if (wt == 4) break
                        skipField(wt, depth + 1)
                    }
                }
                5 -> pos = (pos + 4).coerceAtMost(data.size)
                else -> throw IllegalArgumentException("Unsupported protobuf wire type $wireType")
            }
        }
    }
}

