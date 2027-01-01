package anu.autotcpip.accessibility

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import java.util.Locale

internal data class LocalizedA11yLabels(
    val wirelessPromptTitles: List<String>,
    val alwaysAllowLabels: List<String>,
    val allowButtonLabels: List<String>,
    val usbPromptTitles: List<String>,
    val wirelessRowTitles: List<String>,
    val pairWithCodeTitles: List<String>,
    val wirelessSubpageClues: List<String>,
    val noWifiClues: List<String>,
    val pairingDialogClues: List<String>
)

internal class LocalizedA11yLabelsLoader {

    private val lock = Any()

    @Volatile
    private var cached: LocalizedA11yLabels? = null

    fun get(context: Context): LocalizedA11yLabels {
        return cached ?: synchronized(lock) {
            cached ?: reload(context)
        }
    }

    fun reload(context: Context): LocalizedA11yLabels = synchronized(lock) {
        val loaded = LocalizedA11yLabels(
            wirelessPromptTitles = mergeWithFallbacks(
                loadExternalStrings(context, PKG_SYSTEMUI, "wifi_debugging_title"),
                listOf("allow wireless debugging on this network")
            ),
            alwaysAllowLabels = mergeWithFallbacks(
                loadExternalStrings(context, PKG_SYSTEMUI, "wifi_debugging_always"),
                listOf("always allow on this network", "always allow")
            ),
            allowButtonLabels = mergeWithFallbacks(
                loadExternalStrings(context, PKG_SYSTEMUI, "wifi_debugging_allow"),
                listOf("allow")
            ),
            usbPromptTitles = mergeWithFallbacks(
                loadExternalStrings(context, PKG_SYSTEMUI, "usb_debugging_title"),
                listOf("allow usb debugging", "usb debugging", "rsa key fingerprint")
            ),
            wirelessRowTitles = mergeWithFallbacks(
                loadExternalStrings(
                    context,
                    PKG_SETTINGS,
                    "enable_adb_wireless",
                    "adb_wireless_settings",
                    "adb_wireless_title",
                    "adb_wireless"
                ),
                listOf("wireless debugging")
            ),
            pairWithCodeTitles = mergeWithFallbacks(
                loadExternalStrings(context, PKG_SETTINGS, "adb_pair_method_code_title"),
                listOf("pair device with pairing code", "pair with pairing code")
            ),
            wirelessSubpageClues = mergeWithFallbacks(
                loadExternalStrings(
                    context,
                    PKG_SETTINGS,
                    "adb_pair_method_qrcode_title",
                    "use_wireless_debugging",
                    "adb_wireless_main_switch_title",
                    "adb_wireless_list_empty_off",
                    "adb_paired_devices_title",
                    "adb_wireless_ip_addr_title",
                    "adb_wireless_device_name_title",
                    "adb_wireless_no_network_msg"
                ),
                listOf(
                    "use wireless debugging",
                    "to see available devices",
                    "turn on wireless debugging",
                    "pair device with qr code",
                    "paired devices",
                    "ip address & port",
                    "device name",
                    "connect to a wi-fi network"
                )
            ),
            noWifiClues = mergeWithFallbacks(
                loadExternalStrings(context, PKG_SETTINGS, "adb_wireless_no_network_msg"),
                listOf("connect to a wi-fi network", "not connected to wi-fi")
            ),
            pairingDialogClues = mergeWithFallbacks(
                loadExternalStrings(
                    context,
                    PKG_SETTINGS,
                    "adb_pairing_device_dialog_title",
                    "adb_pairing_device_dialog_pairing_code_label"
                ),
                listOf("pairing code", "pair with device")
            )
        )
        cached = loaded
        Log.i(
            TAG,
            "Loaded localized labels: wirelessRow=${loaded.wirelessRowTitles}, " +
                "pairCode=${loaded.pairWithCodeTitles}, allow=${loaded.allowButtonLabels}"
        )
        loaded
    }

    @SuppressLint("DiscouragedApi")
    private fun loadExternalStrings(
        context: Context,
        pkgName: String,
        vararg resNames: String
    ): List<String> {
        val res = runCatching { context.packageManager.getResourcesForApplication(pkgName) }
            .onFailure { err ->
                Log.w(TAG, "Unable to load resources from $pkgName: ${err.message}")
            }
            .getOrNull() ?: return emptyList()

        return resNames.mapNotNull { name ->
            runCatching {
                val id = res.getIdentifier(name, "string", pkgName)
                if (id == 0) return@runCatching null
                val value = res.getString(id)
                    .replace(FORMAT_SPEC_REGEX, "")
                    .trim()
                    .trimEnd('?', ':', '.')
                    .lowercase(Locale.getDefault())
                value.takeIf { it.isNotEmpty() }
            }.getOrNull()
        }.distinct()
    }

    private fun mergeWithFallbacks(
        dynamicValues: List<String>,
        fallbacks: List<String>
    ): List<String> {
        return (dynamicValues + fallbacks)
            .map { it.trim().lowercase(Locale.getDefault()) }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    companion object {
        private const val TAG = "LocalizedA11yLabels"
        const val PKG_SYSTEMUI = "com.android.systemui"
        const val PKG_SETTINGS = "com.android.settings"
        private val FORMAT_SPEC_REGEX = Regex("""%\d*\$?[sd]""")
    }
}
