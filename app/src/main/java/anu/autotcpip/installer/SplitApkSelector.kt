package anu.autotcpip.installer

import android.content.Context
import android.os.Build
import anu.autotcpip.BundleToolTocParser
import anu.autotcpip.StagedApkItem
import java.util.Locale

internal object SplitApkSelector {

    private val MASTER_VARIANT_REGEX = Regex("""^base-master(?:_(\d+))?\.apk$""", RegexOption.IGNORE_CASE)
    private val VARIANT_SUFFIX_REGEX = Regex("""^(.+?)(?:_(\d+))?\.apk$""", RegexOption.IGNORE_CASE)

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

    fun isConfigSplit(fileName: String): Boolean {
        return detectAbi(fileName) != null ||
            detectDpi(fileName) != null ||
            detectLang(fileName) != null
    }

    fun filterCompatibleSplits(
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
            val deviceLangs = BundleToolTocParser.getDeviceLanguages(context)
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

    fun detectAbi(fileName: String): String? {
        for ((pattern, abi) in ABI_PATTERNS) {
            if (pattern.containsMatchIn(fileName)) return abi
        }
        return null
    }

    fun detectDpi(fileName: String): Int? {
        for ((pattern, dpi) in DPI_PATTERNS) {
            if (pattern.containsMatchIn(fileName)) return dpi
        }
        return null
    }

    fun detectLang(fileName: String): String? {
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
}
