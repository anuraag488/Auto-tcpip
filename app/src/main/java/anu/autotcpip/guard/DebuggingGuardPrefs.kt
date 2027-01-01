package anu.autotcpip.guard

import android.content.Context

internal object DebuggingGuardPrefs {

    private const val PREFS_NAME = "debugging_guard_prefs"

    private const val KEY_AUTO_DISABLE_AUTH_TIMEOUT = "auto_disable_adb_auth_timeout"
    private const val KEY_DISABLE_USB_DEBUG_SELECTED_APPS = "disable_usb_debug_selected_apps"
    private const val KEY_USB_DEBUG_GUARD_PACKAGES = "usb_debug_guard_packages"
    private const val KEY_REENABLE_USB_DEBUG_ON_BACKGROUND = "reenable_usb_debug_on_app_background"
    private const val KEY_REENABLE_USB_DEBUG_SCREEN_OFF = "reenable_usb_debug_screen_off"
    private const val KEY_USB_DEBUG_DISABLED_BY_GUARD = "usb_debug_disabled_by_guard"
    private const val KEY_AUTO_MANAGE_ACCESSIBILITY = "auto_manage_accessibility_service"

    @Volatile
    private var cachedAutoDisableAuthTimeout: Boolean? = null

    @Volatile
    private var cachedDisableUsbDebugForApps: Boolean? = null

    @Volatile
    private var cachedAutoManageAccessibility: Boolean? = null

    @Volatile
    private var cachedReenableOnBackground: Boolean? = null

    @Volatile
    private var cachedReenableOnScreenOff: Boolean? = null

    @Volatile
    private var cachedGuardPackages: Set<String>? = null

    @Volatile
    private var cachedUsbDebugDisabledByGuard: Boolean? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAutoDisableAuthTimeoutEnabled(context: Context): Boolean {
        cachedAutoDisableAuthTimeout?.let { return it }
        return prefs(context).getBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, false).also {
            cachedAutoDisableAuthTimeout = it
        }
    }

    fun setAutoDisableAuthTimeoutEnabled(context: Context, enabled: Boolean) {
        cachedAutoDisableAuthTimeout = enabled
        prefs(context).edit().putBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, enabled).apply()
    }

    fun isDisableUsbDebugForSelectedAppsEnabled(context: Context): Boolean {
        cachedDisableUsbDebugForApps?.let { return it }
        return prefs(context).getBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, false).also {
            cachedDisableUsbDebugForApps = it
        }
    }

    fun setDisableUsbDebugForSelectedApps(context: Context, enabled: Boolean) {
        cachedDisableUsbDebugForApps = enabled
        val editor = prefs(context).edit()
            .putBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, enabled)
        if (enabled) {
            cachedAutoManageAccessibility = true
            editor.putBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, true)
        } else {
            cachedUsbDebugDisabledByGuard = false
            editor.putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)
        }
        editor.apply()
    }

    fun getUsbDebugGuardPackages(context: Context): Set<String> {
        cachedGuardPackages?.let { return it }
        val raw = prefs(context).getStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, emptySet())
        val parsed = raw?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        cachedGuardPackages = parsed
        return parsed
    }

    fun setUsbDebugGuardPackages(context: Context, packages: Set<String>): Set<String> {
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        cachedGuardPackages = cleaned
        prefs(context).edit().putStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, cleaned).apply()
        return cleaned
    }

    fun isReenableUsbDebugOnAppBackgroundEnabled(context: Context): Boolean {
        cachedReenableOnBackground?.let { return it }
        return prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_ON_BACKGROUND, false).also {
            cachedReenableOnBackground = it
        }
    }

    fun setReenableUsbDebugOnAppBackgroundEnabled(context: Context, enabled: Boolean) {
        cachedReenableOnBackground = enabled
        prefs(context).edit().putBoolean(KEY_REENABLE_USB_DEBUG_ON_BACKGROUND, enabled).apply()
    }

    fun isReenableUsbDebugOnScreenOffEnabled(context: Context): Boolean {
        cachedReenableOnScreenOff?.let { return it }
        return prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, false).also {
            cachedReenableOnScreenOff = it
        }
    }

    fun setReenableUsbDebugOnScreenOffEnabled(context: Context, enabled: Boolean) {
        cachedReenableOnScreenOff = enabled
        prefs(context).edit().putBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, enabled).apply()
    }

    fun isUsbDebugDisabledByGuard(context: Context): Boolean {
        cachedUsbDebugDisabledByGuard?.let { return it }
        val stored = prefs(context).getBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)
        cachedUsbDebugDisabledByGuard = stored
        return stored
    }

    fun setUsbDebugDisabledByGuard(context: Context, value: Boolean) {
        cachedUsbDebugDisabledByGuard = value
        prefs(context).edit().putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, value).apply()
    }

    fun isAutoManageAccessibilityEnabled(context: Context): Boolean {
        cachedAutoManageAccessibility?.let { return it }
        return prefs(context).getBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, false).also {
            cachedAutoManageAccessibility = it
        }
    }

    fun setAutoManageAccessibilityEnabled(context: Context, enabled: Boolean) {
        cachedAutoManageAccessibility = enabled
        prefs(context).edit().putBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, enabled).apply()
    }
}
