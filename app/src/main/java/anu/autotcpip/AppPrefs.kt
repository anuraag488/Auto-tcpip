package anu.autotcpip

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

data class SelfUpdateInfo(
    val previousVersion: String?
)

object AppPrefs {

    private const val TAG = "AppPrefs"
    private const val PREFS_NAME = "adb_prefs"

    private const val KEY_IS_PAIRED = "is_paired"
    private const val KEY_START_ON_BOOT = "start_on_boot"
    private const val KEY_START_ON_UI_OPEN = "start_on_ui_open"
    private const val KEY_NOTIFY_WHEN_DONE = "notify_when_done"
    private const val KEY_AUTO_DISABLE_WIRELESS_AFTER_TCPIP = "auto_disable_wireless_after_tcpip"
    private const val KEY_AUTO_ALLOW_DIALOG = "auto_allow_dialog"
    private const val KEY_ALLOW_ANY_WIFI = "allow_any_wifi"
    private const val KEY_TRUSTED_WIFI_LIST = "trusted_wifi_list"
    private const val KEY_LAST_A11Y_ACTION = "last_a11y_action"
    private const val KEY_ADB_SHELL_HISTORY = "adb_shell_history"
    private const val KEY_VERBOSE_LOGGING = "adb_verbose_logging"
    private const val KEY_AUTO_PAIRING_DEADLINE_MS = "auto_pairing_deadline_ms"
    private const val KEY_INSTALLER_SKIP_UI = "installer_skip_ui"
    private const val KEY_INSTALLER_SKIP_UI_ALL_PACKAGES = "installer_skip_ui_all_packages"
    private const val KEY_INSTALLER_SKIP_UI_PACKAGES = "installer_skip_ui_packages"
    private const val KEY_INSTALLER_SKIP_UI_SHOW_NOTIFICATIONS = "installer_skip_ui_show_notifications"
    private const val KEY_INSTALLER_IPC_ENABLED = "installer_ipc_bridge_enabled"
    private const val KEY_INSTALLER_SESSION_FALLBACK = "installer_session_fallback"
    private const val KEY_INSTALLER_USE_PLAY_STORE = "installer_use_play_store"
    private const val KEY_INSTALLER_ALLOW_DOWNGRADE = "installer_allow_downgrade"
    private const val KEY_INSTALLER_ALLOW_TEST = "installer_allow_test"
    private const val KEY_INSTALLER_GRANT_PERMS = "installer_grant_perms"
    private const val KEY_INSTALLER_BYPASS_LOW_SDK = "installer_bypass_low_sdk"
    private const val KEY_SELF_UPDATE_PENDING_AT_MS = "self_update_pending_at_ms"
    private const val KEY_SELF_UPDATE_PREV_VERSION = "self_update_prev_version"

    @Volatile
    private var cachedVerboseLogging: Boolean? = null

    @Volatile
    private var cachedAutoAllowDialog: Boolean? = null

    @Volatile
    private var cachedAutoPairingDeadlineMs: Long? = null

    @Volatile
    private var cachedAllowAnyWifi: Boolean? = null

    @Volatile
    private var cachedTrustedWifiEntries: List<String>? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isPaired(context: Context): Boolean {
        if (prefs(context).getBoolean(KEY_IS_PAIRED, false)) {
            return true
        }
        val inferred = AdbConnectionManager.hasSavedKeys(context) &&
            AdbConnectionManager.hasWriteSecureSettings(context)
        if (inferred) {
            setPaired(context, true)
        }
        return inferred
    }

    fun setPaired(context: Context, paired: Boolean) {
        prefs(context).edit().putBoolean(KEY_IS_PAIRED, paired).apply()
    }

    fun isStartOnBootEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_START_ON_BOOT, true)

    fun setStartOnBootEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()
    }

    fun isStartOnUiOpenEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_START_ON_UI_OPEN, false)

    fun setStartOnUiOpenEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_START_ON_UI_OPEN, enabled).apply()
    }

    fun isNotifyWhenDoneEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIFY_WHEN_DONE, true)

    fun setNotifyWhenDoneEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NOTIFY_WHEN_DONE, enabled).apply()
    }

    fun isAutoDisableWirelessAfterTcpipEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_DISABLE_WIRELESS_AFTER_TCPIP, false)

    fun setAutoDisableWirelessAfterTcpipEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_DISABLE_WIRELESS_AFTER_TCPIP, enabled).apply()
    }

    fun isAutoAllowDialogEnabled(context: Context): Boolean {
        cachedAutoAllowDialog?.let { return it }
        return prefs(context).getBoolean(KEY_AUTO_ALLOW_DIALOG, true).also {
            cachedAutoAllowDialog = it
        }
    }

    fun setAutoAllowDialogEnabled(context: Context, enabled: Boolean) {
        cachedAutoAllowDialog = enabled
        prefs(context).edit().putBoolean(KEY_AUTO_ALLOW_DIALOG, enabled).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
    }

    fun isAllowAnyWifi(context: Context): Boolean {
        cachedAllowAnyWifi?.let { return it }
        return prefs(context).getBoolean(KEY_ALLOW_ANY_WIFI, false).also {
            cachedAllowAnyWifi = it
        }
    }

    fun setAllowAnyWifi(context: Context, allowAny: Boolean) {
        cachedAllowAnyWifi = allowAny
        prefs(context).edit().putBoolean(KEY_ALLOW_ANY_WIFI, allowAny).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
    }

    fun getTrustedWifiRaw(context: Context): String =
        prefs(context).getString(KEY_TRUSTED_WIFI_LIST, "") ?: ""

    fun getTrustedWifiEntries(context: Context): List<String> {
        cachedTrustedWifiEntries?.let { return it }
        return getTrustedWifiRaw(context)
            .lineSequence()
            .map { it.trim().trim('"') }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
            .also { cachedTrustedWifiEntries = it }
    }

    fun hasAutoAllowWifiRules(context: Context): Boolean =
        isAutoAllowDialogEnabled(context) &&
            (isAllowAnyWifi(context) || getTrustedWifiEntries(context).isNotEmpty())

    fun setTrustedWifiRaw(context: Context, rawText: String) {
        val normalized = rawText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        cachedTrustedWifiEntries = normalized
            .lineSequence()
            .map { it.trim().trim('"') }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        prefs(context).edit().putString(KEY_TRUSTED_WIFI_LIST, normalized).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
    }

    fun isVerboseLoggingEnabled(context: Context): Boolean {
        cachedVerboseLogging?.let { return it }
        return prefs(context).getBoolean(KEY_VERBOSE_LOGGING, false).also {
            cachedVerboseLogging = it
        }
    }

    fun setVerboseLoggingEnabled(context: Context, enabled: Boolean) {
        cachedVerboseLogging = enabled
        prefs(context).edit().putBoolean(KEY_VERBOSE_LOGGING, enabled).apply()
    }

    fun getShellCommandHistory(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_ADB_SHELL_HISTORY, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split("\u001F").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun addShellCommandHistory(context: Context, command: String, maxItems: Int = 20) {
        val clean = command.trim()
        if (clean.isEmpty()) return
        val updated = buildList {
            add(clean)
            for (item in getShellCommandHistory(context)) {
                if (item != clean) add(item)
                if (size >= maxItems) break
            }
        }
        prefs(context).edit().putString(KEY_ADB_SHELL_HISTORY, updated.joinToString("\u001F")).apply()
    }

    fun clearShellCommandHistory(context: Context) {
        prefs(context).edit().remove(KEY_ADB_SHELL_HISTORY).apply()
    }

    fun getLastAccessibilityAction(context: Context): String =
        prefs(context).getString(KEY_LAST_A11Y_ACTION, "None") ?: "None"

    fun setLastAccessibilityAction(context: Context, message: String) {
        AdbLogStore.logDebug(context, "Accessibility", "a11y action", message)
        prefs(context).edit().putString(KEY_LAST_A11Y_ACTION, message).apply()
    }

    fun isPackageInstallerEnabled(context: Context): Boolean {
        val component = ComponentName(context.applicationContext, PackageInstallerActivity::class.java)
        val state = context.applicationContext.packageManager.getComponentEnabledSetting(component)
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    fun setPackageInstallerEnabled(context: Context, enabled: Boolean): Boolean {
        return runCatching {
            val component = ComponentName(context.applicationContext, PackageInstallerActivity::class.java)
            val newState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            context.applicationContext.packageManager.setComponentEnabledSetting(
                component,
                newState,
                PackageManager.DONT_KILL_APP
            )
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed toggling PackageInstallerActivity: ${err.message}")
        }.getOrDefault(false)
    }

    fun isInstallerSkipUi(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_SKIP_UI, false)

    fun setInstallerSkipUi(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_SKIP_UI, value).apply()
    }

    fun isInstallerSkipUiAllPackages(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_SKIP_UI_ALL_PACKAGES, true)

    fun setInstallerSkipUiAllPackages(context: Context, allPackages: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_SKIP_UI_ALL_PACKAGES, allPackages).apply()
    }

    fun getInstallerSkipUiPackages(context: Context): Set<String> {
        val stored = prefs(context).getStringSet(KEY_INSTALLER_SKIP_UI_PACKAGES, null)
            ?: return emptySet()
        return stored.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun setInstallerSkipUiPackages(context: Context, packages: Set<String>) {
        val clean = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        prefs(context).edit().putStringSet(KEY_INSTALLER_SKIP_UI_PACKAGES, clean).apply()
    }

    fun isInstallerSkipUiShowNotifications(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_SKIP_UI_SHOW_NOTIFICATIONS, true)

    fun setInstallerSkipUiShowNotifications(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_SKIP_UI_SHOW_NOTIFICATIONS, show).apply()
    }

    fun getDefaultInstallOptions(context: Context): InstallOptions = InstallOptions(
        setPlayStoreInstaller = isInstallerUsePlayStore(context),
        allowDowngrade = isInstallerAllowDowngrade(context),
        allowTestOnly = isInstallerAllowTest(context),
        grantRuntimePermissions = isInstallerGrantPerms(context),
        bypassLowTargetSdk = isInstallerBypassLowSdk(context),
        installAllSplits = false
    )

    fun isInstallerIpcBridgeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_IPC_ENABLED, false)

    fun setInstallerIpcBridgeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_IPC_ENABLED, enabled).apply()
    }

    fun isIpcBridgeCallerAllowed(
        context: Context,
        callerPackages: Collection<String>,
        targetPackageName: String? = null
    ): Boolean {
        if (!isInstallerIpcBridgeEnabled(context)) return false
        if (callerPackages.any { it.equals(context.packageName, ignoreCase = true) }) return true
        if (isInstallerSkipUi(context) && !isInstallerSkipUiAllPackages(context)) {
            val allowed = getInstallerSkipUiPackages(context)
            if (callerPackages.any { pkg -> allowed.any { it.equals(pkg, ignoreCase = true) } }) return true
            val target = targetPackageName?.trim()
            if (!target.isNullOrEmpty() && allowed.any { it.equals(target, ignoreCase = true) }) return true
            return false
        }
        return true
    }

    fun shouldSkipUiForPackage(context: Context, packageName: String?): Boolean {
        if (!isInstallerSkipUi(context)) return false
        if (isInstallerSkipUiAllPackages(context)) return true
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return getInstallerSkipUiPackages(context).any { it.equals(pkg, ignoreCase = true) }
    }

    fun isInstallerSessionFallbackEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_SESSION_FALLBACK, true)

    fun setInstallerSessionFallbackEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_SESSION_FALLBACK, enabled).apply()
    }

    fun isInstallerUsePlayStore(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_USE_PLAY_STORE, true)

    fun setInstallerUsePlayStore(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_USE_PLAY_STORE, value).apply()
    }

    fun isInstallerAllowDowngrade(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_ALLOW_DOWNGRADE, false)

    fun setInstallerAllowDowngrade(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_ALLOW_DOWNGRADE, value).apply()
    }

    fun isInstallerAllowTest(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_ALLOW_TEST, true)

    fun setInstallerAllowTest(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_ALLOW_TEST, value).apply()
    }

    fun isInstallerGrantPerms(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_GRANT_PERMS, false)

    fun setInstallerGrantPerms(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_GRANT_PERMS, value).apply()
    }

    fun isInstallerBypassLowSdk(context: Context): Boolean =
        prefs(context).getBoolean(KEY_INSTALLER_BYPASS_LOW_SDK, false)

    fun setInstallerBypassLowSdk(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_INSTALLER_BYPASS_LOW_SDK, value).apply()
    }

    @SuppressLint("ApplySharedPref")
    fun markSelfUpdatePending(context: Context, previousVersion: String?) {
        prefs(context).edit()
            .putLong(KEY_SELF_UPDATE_PENDING_AT_MS, System.currentTimeMillis())
            .putString(KEY_SELF_UPDATE_PREV_VERSION, previousVersion)
            .commit()
    }

    fun clearSelfUpdatePending(context: Context) {
        prefs(context).edit()
            .remove(KEY_SELF_UPDATE_PENDING_AT_MS)
            .remove(KEY_SELF_UPDATE_PREV_VERSION)
            .apply()
    }

    fun consumeSelfUpdateInfo(
        context: Context,
        maxAgeMs: Long = 10L * 60L * 1000L
    ): SelfUpdateInfo? {
        val sp = prefs(context)
        val ts = sp.getLong(KEY_SELF_UPDATE_PENDING_AT_MS, 0L)
        val prev = sp.getString(KEY_SELF_UPDATE_PREV_VERSION, null)
        clearSelfUpdatePending(context)

        if (ts <= 0L) return null
        val age = System.currentTimeMillis() - ts
        if (age < 0L || age > maxAgeMs) return null
        return SelfUpdateInfo(previousVersion = prev)
    }

    fun startAutoPairingSession(context: Context, durationMs: Long = 90_000L) {
        val deadline = System.currentTimeMillis() + durationMs
        cachedAutoPairingDeadlineMs = deadline
        prefs(context).edit().putLong(KEY_AUTO_PAIRING_DEADLINE_MS, deadline).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
        DebuggingGuardManager.syncAccessibilityServiceStateAsync(context, "auto-pairing-started")
    }

    fun stopAutoPairingSession(context: Context) {
        val hadActiveDeadline = (cachedAutoPairingDeadlineMs
            ?: prefs(context).getLong(KEY_AUTO_PAIRING_DEADLINE_MS, 0L)) > 0L
        cachedAutoPairingDeadlineMs = 0L
        if (!hadActiveDeadline) return
        prefs(context).edit().putLong(KEY_AUTO_PAIRING_DEADLINE_MS, 0L).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
        DebuggingGuardManager.syncAccessibilityServiceStateAsync(context, "auto-pairing-stopped")
    }

    fun getAutoPairingDeadlineMs(context: Context): Long {
        cachedAutoPairingDeadlineMs?.let { return it }
        return prefs(context).getLong(KEY_AUTO_PAIRING_DEADLINE_MS, 0L).also {
            cachedAutoPairingDeadlineMs = it
        }
    }

    fun isAutoPairingActive(context: Context): Boolean {
        val deadline = getAutoPairingDeadlineMs(context)
        if (deadline <= 0L) return false
        if (System.currentTimeMillis() > deadline) {
            stopAutoPairingSession(context)
            AppNotifications.cancelAutoPairingNotification(context)
            return false
        }
        return true
    }
}
