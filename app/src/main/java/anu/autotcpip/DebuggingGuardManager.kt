package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ToggleActionResult(
    val success: Boolean,
    val message: String
)

enum class AccessibilitySyncStatus {
    RUNNING,
    ENABLED_AUTOMATICALLY,
    DISABLED_NOT_NEEDED,
    IDLE_OFF,
    NEEDS_PERMISSION_OR_MANUAL,
    NOT_BOUND
}

object DebuggingGuardManager {

    private const val TAG = "DebuggingGuardManager"
    private const val LOG_SOURCE = "DebugGuard"
    private const val PREFS_NAME = "debugging_guard_prefs"

    private const val KEY_AUTO_DISABLE_AUTH_TIMEOUT = "auto_disable_adb_auth_timeout"
    private const val KEY_DISABLE_USB_DEBUG_SELECTED_APPS = "disable_usb_debug_selected_apps"
    private const val KEY_USB_DEBUG_GUARD_PACKAGES = "usb_debug_guard_packages"
    private const val KEY_REENABLE_USB_DEBUG_ON_BACKGROUND = "reenable_usb_debug_on_app_background"
    private const val KEY_REENABLE_USB_DEBUG_SCREEN_OFF = "reenable_usb_debug_screen_off"
    private const val KEY_USB_DEBUG_DISABLED_BY_GUARD = "usb_debug_disabled_by_guard"
    private const val KEY_AUTO_MANAGE_ACCESSIBILITY = "auto_manage_accessibility_service"

    private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val SETTING_ADB_AUTH_TIMEOUT = "adb_allowed_connection_time"

    private const val ACCESSIBILITY_CHANNEL_ID = "adb_a11y_monitor_channel"
    private const val ACCESSIBILITY_NOTIFICATION_ID = 3901
    private const val REQ_OPEN_ACCESSIBILITY_SETTINGS = 3902
    private const val REQ_ENABLE_ACCESSIBILITY_NOW = 3903
    private const val ACCESSIBILITY_WATCHDOG_WORK_NAME = "accessibility_service_monitor_periodic"

    private const val AUTO_RESTORE_COOLDOWN_MS = 45_000L
    private const val AUTH_TIMEOUT_DEBOUNCE_MS = 500L
    private const val BACKGROUND_REENABLE_DEBOUNCE_MS = 700L
    private const val GUARD_DISABLE_COOLDOWN_MS = 1_500L
    private const val BROADCAST_SYNC_TIMEOUT_MS = 8_000L

    private val AUTH_TIMEOUT_SETTING_KEYS = setOf(
        SETTING_ADB_AUTH_TIMEOUT,
        Settings.Global.ADB_ENABLED,
        SETTING_ADB_WIFI_ENABLED,
        Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
    )

    private val ACCESSIBILITY_SETTING_KEYS = setOf(
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        Settings.Secure.ACCESSIBILITY_ENABLED
    )

    private val TRANSIENT_OVERLAY_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.gms",
        "com.google.android.ext.services",
        "com.android.intentresolver",
        "com.samsung.android.biometrics.app.setting",
        "com.miui.securitycenter"
    )

    private val TRANSIENT_CLASS_PREFIXES = arrayOf(
        "android.widget.",
        "android.view.",
        "android.inputmethodservice."
    )

    private val TRANSIENT_CLASS_KEYWORDS = arrayOf(
        "toast",
        "popupwindow",
        "softinputwindow",
        "inputmethod",
        "autofill"
    )

    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)
    private val tcpipPromptAssistActive = AtomicBoolean(false)
    private val debugToggleMutex = Mutex()
    private val authTimeoutMutex = Mutex()
    private val accessibilitySyncMutex = Mutex()

    @Volatile
    private var accessibilityServiceRef: WeakReference<AccessibilityService>? = null

    @Volatile
    private var cachedGuardPackages: Set<String>? = null

    @Volatile
    private var cachedUsbDebugDisabledByGuard: Boolean? = null

    @Volatile
    private var cachedDefaultImePackage: String? = null

    @Volatile
    private var lastAutoRestoreAttemptMs: Long = 0L

    @Volatile
    private var lastGuardedTriggerPkg: String? = null

    @Volatile
    private var lastGuardedTriggerMs: Long = 0L

    @Volatile
    private var activeGuardedPackage: String? = null

    @Volatile
    private var lastGuardedBeforeScreenOff: String? = null

    @Volatile
    private var pendingAccessibilitySyncJob: Job? = null

    @Volatile
    private var pendingAuthTimeoutJob: Job? = null

    @Volatile
    private var pendingBackgroundReenableJob: Job? = null

    @Volatile
    private var pendingScreenOffReenableJob: Job? = null

    @Volatile
    private var pendingUnlockGuardJob: Job? = null

    @Volatile
    private var pendingGuardDisableJob: Job? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun resetGuardTriggerCooldown() {
        lastGuardedTriggerPkg = null
        lastGuardedTriggerMs = 0L
    }

    // --- Preferences ---

    fun isAutoDisableAuthTimeoutEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, false)

    fun setAutoDisableAuthTimeoutEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit().putBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, enabled).apply()
        ensureStarted(appContext)
        syncBackgroundWatchdogWorker(appContext)
        if (enabled) {
            scheduleDebouncedAuthTimeoutCheck(appContext, "option-enabled", delayMs = 0L)
        }
    }

    fun isDisableUsbDebugForSelectedAppsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, false)

    fun setDisableUsbDebugForSelectedAppsEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        val editor = prefs(appContext).edit()
            .putBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, enabled)

        if (enabled) {
            editor.putBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, true)
            editor.apply()
            ensureStarted(appContext)
            WirelessAdbAccessibilityService.refreshConfiguration()
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "usb-guard-enabled", bypassCooldown = true)
            }
        } else {
            activeGuardedPackage = null
            lastGuardedBeforeScreenOff = null
            resetGuardTriggerCooldown()
            pendingGuardDisableJob?.cancel()
            pendingBackgroundReenableJob?.cancel()
            pendingScreenOffReenableJob?.cancel()
            pendingUnlockGuardJob?.cancel()
            cachedUsbDebugDisabledByGuard = false
            editor.putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)
            editor.apply()
            WirelessAdbAccessibilityService.refreshConfiguration()
            syncBackgroundWatchdogWorker(appContext)
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "usb-guard-disabled", bypassCooldown = true)
            }
        }
    }

    fun getUsbDebugGuardPackages(context: Context): Set<String> {
        cachedGuardPackages?.let { return it }
        val raw = prefs(context).getStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, emptySet())
        val parsed = raw?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        cachedGuardPackages = parsed
        return parsed
    }

    fun setUsbDebugGuardPackages(context: Context, packages: Set<String>) {
        val appContext = context.applicationContext
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        cachedGuardPackages = cleaned
        prefs(appContext).edit().putStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, cleaned).apply()
        WirelessAdbAccessibilityService.refreshConfiguration()
        if (isAutoManageAccessibilityEnabled(appContext)) {
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "guard-packages-updated", bypassCooldown = true)
            }
        }
    }

    fun isReenableUsbDebugOnAppBackgroundEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_ON_BACKGROUND, false)

    fun setReenableUsbDebugOnAppBackgroundEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REENABLE_USB_DEBUG_ON_BACKGROUND, enabled).apply()
        if (enabled) ensureStarted(context)
    }

    fun isReenableUsbDebugOnScreenOffEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, false)

    fun setReenableUsbDebugOnScreenOffEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, enabled).apply()
        if (enabled) ensureStarted(context)
    }

    fun isUsbDebugDisabledByGuard(context: Context): Boolean {
        cachedUsbDebugDisabledByGuard?.let { return it }
        val stored = prefs(context).getBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)
        cachedUsbDebugDisabledByGuard = stored
        return stored
    }

    private fun setUsbDebugDisabledByGuard(context: Context, value: Boolean) {
        cachedUsbDebugDisabledByGuard = value
        prefs(context).edit().putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, value).apply()
    }

    internal fun onUsbDebuggingReenabledExternally(context: Context) {
        resetGuardTriggerCooldown()
        setUsbDebugDisabledByGuard(context.applicationContext, false)
    }

    /**
     * Returns the package name of a guarded app if one is currently active in the foreground,
     * or null when no guarded app is active.
     */
    fun getActiveGuardedForegroundPackage(context: Context): String? {
        val appContext = context.applicationContext
        if (!isDisableUsbDebugForSelectedAppsEnabled(appContext)) return null
        val guarded = getUsbDebugGuardPackages(appContext)
        if (guarded.isEmpty()) return null

        val liveRootPkg = currentForegroundPackageFromService()
        if (!liveRootPkg.isNullOrEmpty()) {
            if (liveRootPkg in guarded && liveRootPkg != appContext.packageName) {
                activeGuardedPackage = liveRootPkg
                return liveRootPkg
            }
            if (!isTransientPackage(liveRootPkg)) {
                return null
            }
        }

        val tracked = activeGuardedPackage
        return if (!tracked.isNullOrEmpty() && tracked in guarded && tracked != appContext.packageName) {
            tracked
        } else {
            null
        }
    }

    fun isAutoManageAccessibilityEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, false)

    fun setAutoManageAccessibilityEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit()
            .putBoolean(KEY_AUTO_MANAGE_ACCESSIBILITY, enabled)
            .apply()
        ensureStarted(appContext)
        syncBackgroundWatchdogWorker(appContext)
        if (!enabled) {
            cancelAccessibilityAlertNotification(appContext)
        } else {
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "auto-manage-enabled", bypassCooldown = true)
            }
        }
    }

    suspend fun setTcpipPromptAssistActive(context: Context, active: Boolean) {
        val appContext = context.applicationContext
        val changed = tcpipPromptAssistActive.compareAndSet(!active, active)
        if (!changed) return
        if (isAutoManageAccessibilityEnabled(appContext)) {
            syncAccessibilityServiceState(
                context = appContext,
                reason = if (active) "tcpip-prompt-assist-start" else "tcpip-prompt-assist-end",
                bypassCooldown = true
            )
        }
    }

    fun syncAccessibilityServiceStateAsync(context: Context, reason: String) {
        val appContext = context.applicationContext
        if (!isAutoManageAccessibilityEnabled(appContext)) return
        guardScope.launch {
            syncAccessibilityServiceState(appContext, reason, bypassCooldown = true)
        }
    }

    /**
     * Runs an Accessibility sync from a BroadcastReceiver on the shared guardScope
     * with an 8-second timeout to prevent ANRs and avoid allocating orphaned scopes.
     */
    fun runBroadcastSync(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult,
        reason: String
    ) {
        val appContext = context.applicationContext
        guardScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_SYNC_TIMEOUT_MS) {
                    syncAccessibilityServiceState(
                        context = appContext,
                        reason = reason,
                        bypassCooldown = true
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    fun isAccessibilityServiceNeeded(context: Context): Boolean {
        val appContext = context.applicationContext
        val guardActive = isDisableUsbDebugForSelectedAppsEnabled(appContext) &&
            getUsbDebugGuardPackages(appContext).isNotEmpty()
        return guardActive ||
            AppPrefs.isAutoPairingActive(appContext) ||
            tcpipPromptAssistActive.get()
    }

    // --- Live System Settings State ---

    fun isDeveloperOptionsEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0
        ) == 1
    }.getOrDefault(false)

    fun isUsbDebuggingEnabled(context: Context): Boolean =
        AdbConnectionManager.isAdbEnabled(context.applicationContext)

    fun isWirelessDebuggingEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(
            context.applicationContext.contentResolver,
            SETTING_ADB_WIFI_ENABLED,
            0
        ) == 1
    }.getOrDefault(false)

    fun getAdbAuthTimeoutMs(context: Context): Long = runCatching {
        Settings.Global.getLong(
            context.applicationContext.contentResolver,
            SETTING_ADB_AUTH_TIMEOUT,
            -1L
        )
    }.getOrDefault(-1L)

    fun isAdbAuthTimeoutDisabled(context: Context): Boolean =
        getAdbAuthTimeoutMs(context) == 0L

    fun formatAdbAuthTimeout(context: Context): String {
        val ms = getAdbAuthTimeoutMs(context)
        return when {
            ms == 0L -> "Disabled (0)"
            ms < 0L -> "Enabled (7 days)"
            ms % 86_400_000L == 0L -> "Enabled (${ms / 86_400_000L} days)"
            else -> "Enabled (${ms} ms)"
        }
    }

    private fun refreshCachedDefaultIme(appContext: Context) {
        cachedDefaultImePackage = runCatching {
            Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )?.substringBefore('/')?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    // --- Lifecycle & Observers ---

    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        if (started.compareAndSet(false, true)) {
            refreshCachedDefaultIme(appContext)
            registerSettingsObservers(appContext)
            registerScreenStateReceiver(appContext)
        }
        syncBackgroundWatchdogWorker(appContext)
    }

    fun onBootCompleted(context: Context) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        guardScope.launch {
            if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "boot")
            }
            if (isAutoManageAccessibilityEnabled(appContext)) {
                delay(8_000L)
                syncAccessibilityServiceState(appContext, "boot", bypassCooldown = true)
            }
        }
    }

    fun onAccessibilityServiceConnected(context: Context) {
        (context as? AccessibilityService)?.let {
            accessibilityServiceRef = WeakReference(it)
        }
        val appContext = context.applicationContext
        ensureStarted(appContext)
        pendingAccessibilitySyncJob?.cancel()
        cancelAccessibilityAlertNotification(appContext)
        AdbLogStore.logDebug(
            appContext,
            "Accessibility",
            "onServiceConnected",
            "Accessibility Service connected."
        )
        if (isAutoDisableAuthTimeoutEnabled(appContext)) {
            scheduleDebouncedAuthTimeoutCheck(appContext, "accessibility-connected", delayMs = 200L)
        }
        if (isAutoManageAccessibilityEnabled(appContext) && !isAccessibilityServiceNeeded(appContext)) {
            scheduleDebouncedAccessibilitySync(appContext, "connected-while-unneeded", delayMs = 2_000L)
        }
    }

    fun onAccessibilityServiceDisconnected(context: Context) {
        accessibilityServiceRef = null
        val appContext = context.applicationContext
        activeGuardedPackage = null
        AdbLogStore.logWarn(
            appContext,
            "Accessibility",
            "onServiceDisconnected",
            "Accessibility Service disconnected."
        )
        if (isAutoManageAccessibilityEnabled(appContext) && isAccessibilityServiceNeeded(appContext)) {
            scheduleDebouncedAccessibilitySync(appContext, "service-disconnected", delayMs = 2_500L)
        }
    }

    private fun currentForegroundPackageFromService(): String? {
        val svc = accessibilityServiceRef?.get() ?: return null
        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return null
        return try {
            root.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                runCatching { root.recycle() }
            }
        }
    }

    private fun isTransientWindowType(event: AccessibilityEvent): Boolean {
        val svc = accessibilityServiceRef?.get() ?: return false
        val windowId = event.windowId
        if (windowId < 0) return false
        val windows = runCatching { svc.windows }.getOrNull() ?: return false
        return try {
            val matchedType = windows.firstOrNull { it.id == windowId }?.type
            matchedType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                matchedType == AccessibilityWindowInfo.TYPE_SYSTEM ||
                matchedType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        } finally {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                @Suppress("DEPRECATION")
                for (w in windows) {
                    runCatching { w.recycle() }
                }
            }
        }
    }

    private fun isTransientPackage(pkg: String): Boolean {
        if (pkg in TRANSIENT_OVERLAY_PACKAGES) return true
        val imePkg = cachedDefaultImePackage
        if (!imePkg.isNullOrEmpty() && pkg.equals(imePkg, ignoreCase = true)) return true
        val lowerPkg = pkg.lowercase(Locale.ROOT)
        return lowerPkg.contains("inputmethod") ||
            lowerPkg.contains("keyboard") ||
            lowerPkg.contains("gboard")
    }

    private fun isTransientWindowEvent(event: AccessibilityEvent, pkg: String): Boolean {
        // 1. Package-level transient check (system overlays + cached default IME)
        if (isTransientPackage(pkg)) return true

        // 2. Class-level transient check (widgets, views, IME windows, toasts, popups, autofill)
        val rawClass = event.className?.toString()?.trim().orEmpty()
        if (rawClass.isNotEmpty()) {
            for (prefix in TRANSIENT_CLASS_PREFIXES) {
                if (rawClass.startsWith(prefix)) return true
            }
            val lowerClass = rawClass.lowercase(Locale.ROOT)
            for (kw in TRANSIENT_CLASS_KEYWORDS) {
                if (lowerClass.contains(kw)) return true
            }
        }

        // 3. Window-type check (IME / system / accessibility overlay)
        return isTransientWindowType(event)
    }

    fun onAccessibilityEvent(context: Context, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val appContext = context.applicationContext
        if (!isDisableUsbDebugForSelectedAppsEnabled(appContext)) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return

        val guarded = getUsbDebugGuardPackages(appContext)
        if (pkg in guarded && pkg != appContext.packageName) {
            triggerGuardDisableForPackage(appContext, pkg, reason = "app-opened:$pkg")
            return
        }

        // Fast zero-IPC exit when no guarded app is active and USB debugging was not disabled by guard
        val disabledByGuard = isUsbDebugDisabledByGuard(appContext)
        if (activeGuardedPackage == null && lastGuardedBeforeScreenOff == null && !disabledByGuard) {
            return
        }

        if (isTransientWindowEvent(event, pkg)) return

        // Non-transient window from another app became active
        activeGuardedPackage = null
        lastGuardedBeforeScreenOff = null
        resetGuardTriggerCooldown()
        pendingGuardDisableJob?.cancel()

        if (!disabledByGuard || !isReenableUsbDebugOnAppBackgroundEnabled(appContext)) return

        pendingBackgroundReenableJob?.cancel()
        pendingBackgroundReenableJob = guardScope.launch {
            delay(BACKGROUND_REENABLE_DEBOUNCE_MS)
            if (activeGuardedPackage != null) return@launch
            if (!isReenableUsbDebugOnAppBackgroundEnabled(appContext)) return@launch
            if (!isUsbDebugDisabledByGuard(appContext)) return@launch

            // Post-debounce verification: ensure the live active root window is NOT a guarded app
            val liveRootPkg = currentForegroundPackageFromService()
            if (!liveRootPkg.isNullOrEmpty() && liveRootPkg in getUsbDebugGuardPackages(appContext)) {
                activeGuardedPackage = liveRootPkg
                return@launch
            }

            if (isUsbDebuggingEnabled(appContext)) {
                setUsbDebugDisabledByGuard(appContext, false)
                return@launch
            }
            val res = setUsbDebuggingEnabled(
                context = appContext,
                enable = true,
                triggeredByGuard = false,
                reason = "app-background:$pkg"
            )
            if (res.success) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "USB debugging on (left guarded app)",
                    "Re-enabled USB debugging after guarded app moved to the background (active: ${liveRootPkg ?: pkg}).",
                    exitCode = 0
                )
                restoreTcpipIfConfigured(appContext)
            } else {
                AdbLogStore.logError(
                    appContext,
                    LOG_SOURCE,
                    "USB debugging on (left guarded app)",
                    res.message,
                    exitCode = 1
                )
            }
        }
    }

    private fun triggerGuardDisableForPackage(appContext: Context, pkg: String, reason: String) {
        pendingBackgroundReenableJob?.cancel()
        pendingScreenOffReenableJob?.cancel()
        activeGuardedPackage = pkg

        val now = SystemClock.elapsedRealtime()
        if (pkg == lastGuardedTriggerPkg && now - lastGuardedTriggerMs < GUARD_DISABLE_COOLDOWN_MS) {
            return
        }
        // If USB debugging is already off (e.g. user manually disabled it), do NOT set disabledByGuard=true.
        if (!isUsbDebuggingEnabled(appContext)) {
            return
        }
        lastGuardedTriggerPkg = pkg
        lastGuardedTriggerMs = now

        pendingGuardDisableJob?.cancel()
        pendingGuardDisableJob = guardScope.launch {
            if (activeGuardedPackage != pkg) return@launch
            val res = setUsbDebuggingEnabled(
                context = appContext,
                enable = false,
                triggeredByGuard = true,
                reason = reason
            )
            if (res.success) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "USB debugging off ($pkg)",
                    "Disabled USB debugging because '$pkg' is in the foreground.",
                    exitCode = 0
                )
            } else {
                AdbLogStore.logError(
                    appContext,
                    LOG_SOURCE,
                    "USB debugging off ($pkg)",
                    res.message,
                    exitCode = 1
                )
            }
        }
    }

    private suspend fun restoreTcpipIfConfigured(appContext: Context) {
        if (WifiNetworkHelper.waitForTcpipPortOpen(
                context = appContext,
                port = AdbConnectionManager.DEFAULT_TCPIP_PORT,
                timeoutMs = 2_500L,
                pollIntervalMs = 250L
            )
        ) {
            AdbConnectionManager.disableWirelessDebuggingAfterTcpipIfEnabled(appContext)
            return
        }
        val pm = appContext.getSystemService(PowerManager::class.java)
        val km = appContext.getSystemService(KeyguardManager::class.java)
        if ((pm != null && !pm.isInteractive) || (km != null && km.isKeyguardLocked)) {
            return
        }
        if (!AppPrefs.isPaired(appContext)) return
        if (!WifiNetworkHelper.isWifiConnected(appContext)) return
        if (!AdbConnectionManager.hasLocalNetworkPermission(appContext)) return
        val req = OneTimeWorkRequestBuilder<EnableTcpipWorker>()
            .addTag(EnableTcpipWorker.WORK_TAG)
            .setInputData(workDataOf(EnableTcpipWorker.KEY_IS_BACKGROUND_AUTO to true))
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            "usb_guard_restore_tcpip",
            ExistingWorkPolicy.KEEP,
            req
        )
    }

    private fun registerSettingsObservers(appContext: Context) {
        val cr = appContext.contentResolver
        val handler = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val key = uri?.lastPathSegment.orEmpty()
                if (key == Settings.Secure.DEFAULT_INPUT_METHOD) {
                    refreshCachedDefaultIme(appContext)
                    return
                }
                if (isAutoDisableAuthTimeoutEnabled(appContext) && key in AUTH_TIMEOUT_SETTING_KEYS) {
                    scheduleDebouncedAuthTimeoutCheck(appContext, "observer:$key")
                }
                if (isAutoManageAccessibilityEnabled(appContext) && key in ACCESSIBILITY_SETTING_KEYS) {
                    scheduleDebouncedAccessibilitySync(appContext, "observer:$key", delayMs = 2_000L)
                }
            }
        }

        val uris = listOf(
            Settings.Global.getUriFor(SETTING_ADB_AUTH_TIMEOUT),
            Settings.Global.getUriFor(Settings.Global.ADB_ENABLED),
            Settings.Global.getUriFor(SETTING_ADB_WIFI_ENABLED),
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
            Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD)
        )
        for (u in uris) {
            runCatching { cr.registerContentObserver(u, false, observer) }
                .onFailure { Log.w(TAG, "Failed registering observer for $u: ${it.message}") }
        }
    }

    private fun registerScreenStateReceiver(appContext: Context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        lastGuardedBeforeScreenOff = activeGuardedPackage
                        activeGuardedPackage = null
                        resetGuardTriggerCooldown()
                        pendingGuardDisableJob?.cancel()
                        pendingBackgroundReenableJob?.cancel()
                        pendingUnlockGuardJob?.cancel()
                        if (isReenableUsbDebugOnScreenOffEnabled(appContext) &&
                            isUsbDebugDisabledByGuard(appContext) &&
                            !isUsbDebuggingEnabled(appContext)
                        ) {
                            pendingScreenOffReenableJob?.cancel()
                            pendingScreenOffReenableJob = guardScope.launch {
                                val res = setUsbDebuggingEnabled(
                                    context = appContext,
                                    enable = true,
                                    triggeredByGuard = false,
                                    reason = "screen-off"
                                )
                                if (res.success) {
                                    AdbLogStore.logInfo(
                                        appContext,
                                        LOG_SOURCE,
                                        "USB debugging on (screen off)",
                                        "Re-enabled USB debugging when the screen turned off.",
                                        exitCode = 0
                                    )
                                    restoreTcpipIfConfigured(appContext)
                                } else {
                                    AdbLogStore.logError(
                                        appContext,
                                        LOG_SOURCE,
                                        "USB debugging on (screen off)",
                                        res.message,
                                        exitCode = 1
                                    )
                                }
                            }
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        pendingScreenOffReenableJob?.cancel()
                        pendingUnlockGuardJob?.cancel()
                        pendingUnlockGuardJob = guardScope.launch {
                            if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                                enforceDisableAuthTimeoutIfNeeded(appContext, "screen-unlocked")
                            }
                            if (isAutoManageAccessibilityEnabled(appContext)) {
                                syncAccessibilityServiceState(appContext, "screen-unlocked")
                            }
                            if (isDisableUsbDebugForSelectedAppsEnabled(appContext)) {
                                delay(350L)
                                val guarded = getUsbDebugGuardPackages(appContext)
                                val activePkg = currentForegroundPackageFromService()
                                    ?: lastGuardedBeforeScreenOff
                                lastGuardedBeforeScreenOff = null
                                if (!activePkg.isNullOrEmpty() && activePkg in guarded) {
                                    triggerGuardDisableForPackage(
                                        appContext,
                                        activePkg,
                                        reason = "screen-unlocked:$activePkg"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure {
            Log.w(TAG, "Failed registering screen receiver: ${it.message}")
        }
    }

    private fun scheduleDebouncedAuthTimeoutCheck(
        appContext: Context,
        reason: String,
        delayMs: Long = AUTH_TIMEOUT_DEBOUNCE_MS
    ) {
        pendingAuthTimeoutJob?.cancel()
        pendingAuthTimeoutJob = guardScope.launch {
            if (delayMs > 0L) delay(delayMs)
            enforceDisableAuthTimeoutIfNeeded(appContext, reason)
        }
    }

    private fun scheduleDebouncedAccessibilitySync(
        appContext: Context,
        reason: String,
        delayMs: Long
    ) {
        pendingAccessibilitySyncJob?.cancel()
        pendingAccessibilitySyncJob = guardScope.launch {
            delay(delayMs)
            syncAccessibilityServiceState(appContext, reason)
        }
    }

    fun syncBackgroundWatchdogWorker(context: Context) {
        val appContext = context.applicationContext
        val wm = WorkManager.getInstance(appContext)
        val needWatchdog = isAutoDisableAuthTimeoutEnabled(appContext) ||
            (isAutoManageAccessibilityEnabled(appContext) && isAccessibilityServiceNeeded(appContext))
        if (needWatchdog) {
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<AccessibilityMonitorWorker>(
                2, TimeUnit.HOURS,
                30, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(
                ACCESSIBILITY_WATCHDOG_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        } else {
            wm.cancelUniqueWork(ACCESSIBILITY_WATCHDOG_WORK_NAME)
        }
    }

    // --- Toggle Actions (Mutex-serialized) ---

    suspend fun setDeveloperOptionsEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            if (!enable) {
                if (isUsbDebuggingEnabled(appContext)) {
                    writeGlobalIntSetting(appContext, Settings.Global.ADB_ENABLED, 0, "USB debugging")
                }
                if (isWirelessDebuggingEnabled(appContext)) {
                    writeGlobalIntSetting(appContext, SETTING_ADB_WIFI_ENABLED, 0, "Wireless debugging")
                }
                setUsbDebugDisabledByGuard(appContext, false)
            }
            val res = writeGlobalIntSetting(
                appContext,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                if (enable) 1 else 0,
                "Developer options"
            )
            if (res.success && enable && isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "developer-options-enabled")
            }
            res
        }
    }

    suspend fun setUsbDebuggingEnabled(
        context: Context,
        enable: Boolean,
        triggeredByGuard: Boolean = false,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            val res = writeGlobalIntSetting(
                appContext,
                Settings.Global.ADB_ENABLED,
                if (enable) 1 else 0,
                "USB debugging"
            )
            if (res.success) {
                if (enable) {
                    resetGuardTriggerCooldown()
                    setUsbDebugDisabledByGuard(appContext, false)
                    if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "usb-debugging-enabled:$reason")
                    }
                } else {
                    setUsbDebugDisabledByGuard(appContext, triggeredByGuard)
                }
            }
            res
        }
    }

    suspend fun setWirelessDebuggingEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        debugToggleMutex.withLock {
            if (enable && !isDeveloperOptionsEnabled(appContext)) {
                writeGlobalIntSetting(
                    appContext,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    1,
                    "Developer options"
                )
            }
            val res = writeGlobalIntSetting(
                appContext,
                SETTING_ADB_WIFI_ENABLED,
                if (enable) 1 else 0,
                "Wireless debugging"
            )
            if (res.success && enable && isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "wireless-debugging-enabled")
            }
            res
        }
    }

    suspend fun disableAdbAuthTimeoutNow(
        context: Context,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        authTimeoutMutex.withLock {
            if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                val ok = runCatching {
                    Settings.Global.putLong(appContext.contentResolver, SETTING_ADB_AUTH_TIMEOUT, 0L)
                }.getOrDefault(false)
                if (ok && isAdbAuthTimeoutDisabled(appContext)) {
                    AdbLogStore.logInfo(
                        appContext,
                        LOG_SOURCE,
                        "ADB auth timeout = 0 ($reason)",
                        "Disabled ADB authorization timeout (0).",
                        exitCode = 0
                    )
                    return@withLock ToggleActionResult(
                        success = true,
                        message = "ADB authorization timeout disabled (0)."
                    )
                }
            }

            val adbRes = LocalAdbCommandRunner.runShellCommand(
                appContext,
                "settings put global $SETTING_ADB_AUTH_TIMEOUT 0",
                timeoutMs = 10_000L,
                source = LOG_SOURCE
            )
            if (adbRes.success && isAdbAuthTimeoutDisabled(appContext)) {
                ToggleActionResult(
                    success = true,
                    message = "ADB authorization timeout disabled (0) via local ADB."
                )
            } else {
                val msg = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                    "WRITE_SECURE_SETTINGS is not granted and local ADB is unavailable."
                } else {
                    "Failed to disable ADB authorization timeout: ${adbRes.output}"
                }
                AdbLogStore.logError(appContext, LOG_SOURCE, "ADB auth timeout = 0 ($reason)", msg)
                ToggleActionResult(success = false, message = msg)
            }
        }
    }

    suspend fun enforceDisableAuthTimeoutIfNeeded(
        context: Context,
        reason: String
    ): Boolean {
        val appContext = context.applicationContext
        if (!isAutoDisableAuthTimeoutEnabled(appContext)) return false
        if (isAdbAuthTimeoutDisabled(appContext)) return false
        return disableAdbAuthTimeoutNow(appContext, reason).success
    }

    private suspend fun writeGlobalIntSetting(
        appContext: Context,
        key: String,
        value: Int,
        label: String
    ): ToggleActionResult {
        val verb = if (value == 1) "Enabled" else "Disabled"
        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val writeOk = runCatching {
                Settings.Global.putInt(appContext.contentResolver, key, value)
            }.getOrDefault(false)
            val actual = runCatching {
                Settings.Global.getInt(appContext.contentResolver, key, -1)
            }.getOrDefault(-1)
            if (writeOk && actual == value) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "settings put global $key $value",
                    "$verb $label.",
                    exitCode = 0
                )
                return ToggleActionResult(success = true, message = "$verb $label.")
            }
        }

        val adbRes = LocalAdbCommandRunner.runShellCommand(
            appContext,
            "settings put global $key $value",
            timeoutMs = 10_000L,
            source = LOG_SOURCE
        )
        val actualAfterAdb = runCatching {
            Settings.Global.getInt(appContext.contentResolver, key, -1)
        }.getOrDefault(-1)
        return if (adbRes.success && actualAfterAdb == value) {
            ToggleActionResult(
                success = true,
                message = "$verb $label via local ADB."
            )
        } else {
            val detail = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                "WRITE_SECURE_SETTINGS is not granted and local ADB failed (${adbRes.output})."
            } else {
                "Unable to update $label (current value: $actualAfterAdb)."
            }
            AdbLogStore.logError(appContext, LOG_SOURCE, "settings put global $key $value", detail)
            ToggleActionResult(success = false, message = detail)
        }
    }

    // --- On-Demand Accessibility Service Management (Mutex-serialized) ---

    suspend fun syncAccessibilityServiceState(
        context: Context,
        reason: String,
        bypassCooldown: Boolean = false
    ): AccessibilitySyncStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        accessibilitySyncMutex.withLock {
            val needed = isAccessibilityServiceNeeded(appContext)
            val enabledInSettings = AdbConnectionManager.isAccessibilityServiceEnabled(appContext)
            val isBound = WirelessAdbAccessibilityService.isConnected

            syncBackgroundWatchdogWorker(appContext)

            if (!needed) {
                cancelAccessibilityAlertNotification(appContext)
                if (isAutoManageAccessibilityEnabled(appContext) && enabledInSettings) {
                    val turnedOff = setAccessibilityServiceEnabledLocked(
                        appContext = appContext,
                        enable = false,
                        bounceIfAlreadyListed = false,
                        reason = reason
                    )
                    if (turnedOff) {
                        return@withLock AccessibilitySyncStatus.DISABLED_NOT_NEEDED
                    }
                }
                return@withLock if (enabledInSettings && isBound) {
                    AccessibilitySyncStatus.RUNNING
                } else {
                    AccessibilitySyncStatus.IDLE_OFF
                }
            }

            if (enabledInSettings && isBound) {
                cancelAccessibilityAlertNotification(appContext)
                return@withLock AccessibilitySyncStatus.RUNNING
            }

            val now = SystemClock.elapsedRealtime()
            val canAttemptAutoEnable = isAutoManageAccessibilityEnabled(appContext) &&
                AdbConnectionManager.hasWriteSecureSettings(appContext) &&
                (bypassCooldown || now - lastAutoRestoreAttemptMs >= AUTO_RESTORE_COOLDOWN_MS)

            if (canAttemptAutoEnable) {
                lastAutoRestoreAttemptMs = now
                val enabledOk = setAccessibilityServiceEnabledLocked(
                    appContext = appContext,
                    enable = true,
                    bounceIfAlreadyListed = enabledInSettings && !isBound,
                    reason = reason
                )
                if (enabledOk) {
                    delay(1_500L)
                    if (AdbConnectionManager.isAccessibilityServiceEnabled(appContext) &&
                        WirelessAdbAccessibilityService.isConnected
                    ) {
                        cancelAccessibilityAlertNotification(appContext)
                        return@withLock AccessibilitySyncStatus.ENABLED_AUTOMATICALLY
                    }
                }
            }

            val status = if (!enabledInSettings) {
                AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL
            } else {
                AccessibilitySyncStatus.NOT_BOUND
            }

            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "sync ($reason)",
                when (status) {
                    AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL ->
                        "Accessibility Service is required but currently disabled."
                    else ->
                        "Accessibility Service is enabled in Android settings but not currently running."
                },
                exitCode = 1
            )

            if (isAutoManageAccessibilityEnabled(appContext)) {
                postAccessibilityAlertNotification(appContext, status)
            }
            status
        }
    }

    private suspend fun setAccessibilityServiceEnabledLocked(
        appContext: Context,
        enable: Boolean,
        bounceIfAlreadyListed: Boolean,
        reason: String
    ): Boolean {
        if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            if (enable) {
                AdbLogStore.logError(
                    appContext,
                    "Accessibility",
                    "enable ($reason)",
                    "Cannot auto-enable Accessibility Service: WRITE_SECURE_SETTINGS is not granted."
                )
            }
            return false
        }

        val component = ComponentName(appContext, WirelessAdbAccessibilityService::class.java)
        val fullFlat = component.flattenToString()
        val shortFlat = component.flattenToShortString()

        return runCatching {
            val cr = appContext.contentResolver
            fun readOtherServices(): List<String> = Settings.Secure.getString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
                .split(':')
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() &&
                        !it.equals(fullFlat, ignoreCase = true) &&
                        !it.equals(shortFlat, ignoreCase = true)
                }

            if (!enable) {
                synchronized(AdbConnectionManager.accessibilitySettingsLock) {
                    val others = readOtherServices()
                    Settings.Secure.putString(
                        cr,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        others.joinToString(":")
                    )
                    if (others.isEmpty()) {
                        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
                    }
                }
                AdbLogStore.logInfo(
                    appContext,
                    "Accessibility",
                    "disable ($reason)",
                    "Disabled $fullFlat because no active feature currently requires it.",
                    exitCode = 0
                )
                return@runCatching true
            }

            if (bounceIfAlreadyListed) {
                synchronized(AdbConnectionManager.accessibilitySettingsLock) {
                    Settings.Secure.putString(
                        cr,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        readOtherServices().joinToString(":")
                    )
                }
                delay(400L)
            }

            synchronized(AdbConnectionManager.accessibilitySettingsLock) {
                val updated = (readOtherServices() + fullFlat).joinToString(":")
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }

            AdbLogStore.logInfo(
                appContext,
                "Accessibility",
                "enable ($reason)",
                "Enabled $fullFlat via WRITE_SECURE_SETTINGS.",
                exitCode = 0
            )
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed updating Accessibility Service ($enable): ${err.message}")
            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "${if (enable) "enable" else "disable"} ($reason)",
                "Failed updating Accessibility Service: ${err.message ?: err.javaClass.simpleName}"
            )
        }.getOrDefault(false)
    }

    private fun postAccessibilityAlertNotification(
        appContext: Context,
        status: AccessibilitySyncStatus
    ) {
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                ACCESSIBILITY_CHANNEL_ID,
                "Accessibility Service Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when the Accessibility Service is required but could not be started automatically."
            }
        )

        val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val settingsPi = PendingIntent.getActivity(
            appContext,
            REQ_OPEN_ACCESSIBILITY_SETTINGS,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (status == AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL) {
            "Accessibility Service is off"
        } else {
            "Accessibility Service is not running"
        }
        val body = if (status == AccessibilitySyncStatus.NEEDS_PERMISSION_OR_MANUAL) {
            "USB Debugging App Guard needs the Auto TCP/IP Accessibility Service. Tap Enable Now or open Accessibility Settings."
        } else {
            "The Accessibility Service is enabled in Android settings but not currently active. Tap Enable Now to restart it."
        }

        val builder = NotificationCompat.Builder(appContext, ACCESSIBILITY_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_adb)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(settingsPi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(android.R.drawable.ic_menu_preferences, "Settings", settingsPi)

        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val restoreIntent = Intent(appContext, AccessibilityRestoreReceiver::class.java).apply {
                action = AccessibilityRestoreReceiver.ACTION_RESTORE_NOW
            }
            val restorePi = PendingIntent.getBroadcast(
                appContext,
                REQ_ENABLE_ACCESSIBILITY_NOW,
                restoreIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_menu_rotate, "Enable Now", restorePi)
        }

        nm.notify(ACCESSIBILITY_NOTIFICATION_ID, builder.build())
    }

    fun cancelAccessibilityAlertNotification(context: Context) {
        val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
        nm?.cancel(ACCESSIBILITY_NOTIFICATION_ID)
    }
}
