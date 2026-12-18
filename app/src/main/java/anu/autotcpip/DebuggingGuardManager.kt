package anu.autotcpip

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
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ToggleActionResult(
    val success: Boolean,
    val message: String,
    val usedAdbFallback: Boolean = false
)

enum class AccessibilityHealthStatus {
    HEALTHY,
    RESTORED,
    DISABLED,
    NOT_RUNNING
}

object DebuggingGuardManager {

    private const val TAG = "DebuggingGuardManager"
    private const val LOG_SOURCE = "DebugGuard"
    private const val PREFS_NAME = "debugging_guard_prefs"

    private const val KEY_AUTO_DISABLE_AUTH_TIMEOUT = "auto_disable_adb_auth_timeout"
    private const val KEY_DISABLE_USB_DEBUG_SELECTED_APPS = "disable_usb_debug_selected_apps"
    private const val KEY_USB_DEBUG_GUARD_PACKAGES = "usb_debug_guard_packages"
    private const val KEY_REENABLE_USB_DEBUG_SCREEN_OFF = "reenable_usb_debug_screen_off"
    private const val KEY_USB_DEBUG_DISABLED_BY_GUARD = "usb_debug_disabled_by_guard"
    private const val KEY_MONITOR_ACCESSIBILITY = "monitor_accessibility_service"
    private const val KEY_AUTO_RESTORE_ACCESSIBILITY = "auto_restore_accessibility_service"

    private const val SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val SETTING_ADB_AUTH_TIMEOUT = "adb_allowed_connection_time"

    private const val A11Y_MONITOR_CHANNEL_ID = "adb_a11y_monitor_channel"
    private const val A11Y_MONITOR_NOTIFICATION_ID = 3901
    private const val REQ_OPEN_A11Y_SETTINGS = 3902
    private const val REQ_RESTORE_A11Y_NOW = 3903
    private const val A11Y_MONITOR_WORK_NAME = "accessibility_service_monitor_periodic"
    private const val AUTO_RESTORE_COOLDOWN_MS = 60_000L

    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    @Volatile
    private var lastAutoRestoreAttemptMs: Long = 0L

    @Volatile
    private var lastGuardedTriggerPkg: String? = null

    @Volatile
    private var lastGuardedTriggerMs: Long = 0L

    @Volatile
    private var pendingA11yCheckJob: Job? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // --- Preferences ---

    fun isAutoDisableAuthTimeoutEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, false)

    fun setAutoDisableAuthTimeoutEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_DISABLE_AUTH_TIMEOUT, enabled).apply()
        if (enabled) {
            ensureStarted(context)
            guardScope.launch {
                enforceDisableAuthTimeoutIfNeeded(context.applicationContext, "option-enabled")
            }
        }
    }

    fun isDisableUsbDebugForSelectedAppsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, false)

    fun setDisableUsbDebugForSelectedAppsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DISABLE_USB_DEBUG_SELECTED_APPS, enabled).apply()
        if (enabled) ensureStarted(context)
    }

    fun getUsbDebugGuardPackages(context: Context): Set<String> {
        val raw = prefs(context).getStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, emptySet())
        return raw?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
    }

    fun setUsbDebugGuardPackages(context: Context, packages: Set<String>) {
        val cleaned = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        prefs(context).edit().putStringSet(KEY_USB_DEBUG_GUARD_PACKAGES, cleaned).apply()
    }

    fun isReenableUsbDebugOnScreenOffEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, false)

    fun setReenableUsbDebugOnScreenOffEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REENABLE_USB_DEBUG_SCREEN_OFF, enabled).apply()
        if (enabled) ensureStarted(context)
    }

    fun isUsbDebugDisabledByGuard(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, false)

    private fun setUsbDebugDisabledByGuard(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_USB_DEBUG_DISABLED_BY_GUARD, value).apply()
    }

    fun isMonitorAccessibilityEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MONITOR_ACCESSIBILITY, false)

    fun setMonitorAccessibilityEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MONITOR_ACCESSIBILITY, enabled).apply()
        ensureStarted(context)
        syncAccessibilityMonitorWorker(context.applicationContext)
        if (!enabled) {
            cancelAccessibilityAlertNotification(context.applicationContext)
        } else {
            guardScope.launch {
                checkAccessibilityHealth(context.applicationContext, "monitor-enabled")
            }
        }
    }

    fun isAutoRestoreAccessibilityEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_RESTORE_ACCESSIBILITY, true)

    fun setAutoRestoreAccessibilityEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_RESTORE_ACCESSIBILITY, enabled).apply()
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
            ms < 0L -> "Enabled (default 7d)"
            ms % 86_400_000L == 0L -> "Enabled (${ms / 86_400_000L}d)"
            else -> "Enabled (${ms}ms)"
        }
    }

    // --- Lifecycle & Observers ---

    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        if (started.compareAndSet(false, true)) {
            registerSettingsObservers(appContext)
            registerScreenStateReceiver(appContext)
        }
        syncAccessibilityMonitorWorker(appContext)
    }

    fun onBootCompleted(context: Context) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        guardScope.launch {
            if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                enforceDisableAuthTimeoutIfNeeded(appContext, "boot")
            }
            if (isMonitorAccessibilityEnabled(appContext)) {
                delay(10_000L)
                checkAccessibilityHealth(appContext, "boot")
            }
        }
    }

    fun onAccessibilityServiceConnected(context: Context) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        pendingA11yCheckJob?.cancel()
        cancelAccessibilityAlertNotification(appContext)
        AdbLogStore.logDebug(
            appContext,
            "Accessibility",
            "onServiceConnected",
            "WirelessAdbAccessibilityService connected."
        )
        if (isAutoDisableAuthTimeoutEnabled(appContext)) {
            guardScope.launch {
                enforceDisableAuthTimeoutIfNeeded(appContext, "a11y-connected")
            }
        }
    }

    fun onAccessibilityServiceDisconnected(context: Context) {
        val appContext = context.applicationContext
        AdbLogStore.logWarn(
            appContext,
            "Accessibility",
            "onServiceDisconnected",
            "WirelessAdbAccessibilityService disconnected."
        )
        if (isMonitorAccessibilityEnabled(appContext)) {
            scheduleDebouncedAccessibilityCheck(appContext, "service-disconnected", delayMs = 3_000L)
        }
    }

    fun onAccessibilityEvent(context: Context, event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val appContext = context.applicationContext
        if (!isDisableUsbDebugForSelectedAppsEnabled(appContext)) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty() || pkg == appContext.packageName) return

        val guarded = getUsbDebugGuardPackages(appContext)
        if (pkg !in guarded) return

        val now = SystemClock.elapsedRealtime()
        if (pkg == lastGuardedTriggerPkg && now - lastGuardedTriggerMs < 1_500L) {
            return
        }
        if (!isUsbDebuggingEnabled(appContext)) {
            return
        }
        lastGuardedTriggerPkg = pkg
        lastGuardedTriggerMs = now

        guardScope.launch {
            val res = setUsbDebuggingEnabled(
                context = appContext,
                enable = false,
                triggeredByGuard = true,
                reason = "app-opened:$pkg"
            )
            if (res.success) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "usb_debug=0 ($pkg)",
                    "Disabled USB debugging because guarded app '$pkg' entered foreground.",
                    exitCode = 0
                )
            } else {
                AdbLogStore.logError(
                    appContext,
                    LOG_SOURCE,
                    "usb_debug=0 ($pkg)",
                    res.message,
                    exitCode = 1
                )
            }
        }
    }

    private fun registerSettingsObservers(appContext: Context) {
        val cr = appContext.contentResolver
        val handler = Handler(Looper.getMainLooper())
        val observer = object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val key = uri?.lastPathSegment.orEmpty()
                if (isAutoDisableAuthTimeoutEnabled(appContext) &&
                    key in setOf(
                        SETTING_ADB_AUTH_TIMEOUT,
                        Settings.Global.ADB_ENABLED,
                        SETTING_ADB_WIFI_ENABLED,
                        Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
                    )
                ) {
                    guardScope.launch {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "observer:$key")
                    }
                }
                if (isMonitorAccessibilityEnabled(appContext) &&
                    key in setOf(
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        Settings.Secure.ACCESSIBILITY_ENABLED
                    )
                ) {
                    scheduleDebouncedAccessibilityCheck(appContext, "observer:$key", delayMs = 2_000L)
                }
            }
        }

        val uris = listOf(
            Settings.Global.getUriFor(SETTING_ADB_AUTH_TIMEOUT),
            Settings.Global.getUriFor(Settings.Global.ADB_ENABLED),
            Settings.Global.getUriFor(SETTING_ADB_WIFI_ENABLED),
            Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED)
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
                        if (isReenableUsbDebugOnScreenOffEnabled(appContext) &&
                            !isUsbDebuggingEnabled(appContext)
                        ) {
                            guardScope.launch {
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
                                        "usb_debug=1 (screen-off)",
                                        "Re-enabled USB debugging on screen off.",
                                        exitCode = 0
                                    )
                                } else {
                                    AdbLogStore.logError(
                                        appContext,
                                        LOG_SOURCE,
                                        "usb_debug=1 (screen-off)",
                                        res.message,
                                        exitCode = 1
                                    )
                                }
                            }
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        guardScope.launch {
                            if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                                enforceDisableAuthTimeoutIfNeeded(appContext, "user-present")
                            }
                            if (isMonitorAccessibilityEnabled(appContext)) {
                                checkAccessibilityHealth(appContext, "user-present")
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

    private fun scheduleDebouncedAccessibilityCheck(
        appContext: Context,
        reason: String,
        delayMs: Long
    ) {
        pendingA11yCheckJob?.cancel()
        pendingA11yCheckJob = guardScope.launch {
            delay(delayMs)
            checkAccessibilityHealth(appContext, reason)
        }
    }

    fun syncAccessibilityMonitorWorker(context: Context) {
        val appContext = context.applicationContext
        val wm = WorkManager.getInstance(appContext)
        if (isMonitorAccessibilityEnabled(appContext)) {
            val req = PeriodicWorkRequestBuilder<AccessibilityMonitorWorker>(15, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(
                A11Y_MONITOR_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        } else {
            wm.cancelUniqueWork(A11Y_MONITOR_WORK_NAME)
        }
    }

    // --- Toggle Actions ---

    suspend fun setDeveloperOptionsEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val res = writeGlobalIntSetting(
            appContext,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            if (enable) 1 else 0,
            "Developer options"
        )
        if (res.success && enable && isAutoDisableAuthTimeoutEnabled(appContext)) {
            enforceDisableAuthTimeoutIfNeeded(appContext, "dev-options-enabled")
        }
        res
    }

    suspend fun setUsbDebuggingEnabled(
        context: Context,
        enable: Boolean,
        triggeredByGuard: Boolean = false,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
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
            Settings.Global.ADB_ENABLED,
            if (enable) 1 else 0,
            "USB debugging"
        )
        if (res.success) {
            if (enable) {
                setUsbDebugDisabledByGuard(appContext, false)
                if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                    enforceDisableAuthTimeoutIfNeeded(appContext, "usb-debug-enabled:$reason")
                }
            } else if (triggeredByGuard) {
                setUsbDebugDisabledByGuard(appContext, true)
            }
        }
        res
    }

    suspend fun setWirelessDebuggingEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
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
            enforceDisableAuthTimeoutIfNeeded(appContext, "wireless-debug-enabled")
        }
        res
    }

    suspend fun disableAdbAuthTimeoutNow(
        context: Context,
        reason: String = "manual"
    ): ToggleActionResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            val ok = runCatching {
                Settings.Global.putLong(appContext.contentResolver, SETTING_ADB_AUTH_TIMEOUT, 0L)
            }.getOrDefault(false)
            if (ok && isAdbAuthTimeoutDisabled(appContext)) {
                AdbLogStore.logInfo(
                    appContext,
                    LOG_SOURCE,
                    "$SETTING_ADB_AUTH_TIMEOUT=0 ($reason)",
                    "Disabled ADB authorization timeout (0).",
                    exitCode = 0
                )
                return@withContext ToggleActionResult(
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
                message = "ADB authorization timeout disabled (0) via local ADB.",
                usedAdbFallback = true
            )
        } else {
            val msg = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                "Failed: WRITE_SECURE_SETTINGS not granted and local ADB unavailable."
            } else {
                "Failed to disable ADB authorization timeout: ${adbRes.output}"
            }
            AdbLogStore.logError(appContext, LOG_SOURCE, "$SETTING_ADB_AUTH_TIMEOUT=0 ($reason)", msg)
            ToggleActionResult(success = false, message = msg)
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
                message = "$verb $label via local ADB.",
                usedAdbFallback = true
            )
        } else {
            val detail = if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
                "WRITE_SECURE_SETTINGS not granted and local ADB failed (${adbRes.output})."
            } else {
                "Unable to change $label (current=$actualAfterAdb)."
            }
            AdbLogStore.logError(appContext, LOG_SOURCE, "settings put global $key $value", detail)
            ToggleActionResult(success = false, message = detail)
        }
    }

    // --- Accessibility Service Monitor & Auto-Restore ---

    suspend fun checkAccessibilityHealth(
        context: Context,
        reason: String
    ): AccessibilityHealthStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val enabledInSettings = AdbConnectionManager.isAccessibilityServiceEnabled(appContext)
        val isBound = WirelessAdbAccessibilityService.isConnected

        if (enabledInSettings && isBound) {
            cancelAccessibilityAlertNotification(appContext)
            return@withContext AccessibilityHealthStatus.HEALTHY
        }

        val canAttemptAutoRestore = isAutoRestoreAccessibilityEnabled(appContext) &&
            AdbConnectionManager.hasWriteSecureSettings(appContext) &&
            (SystemClock.elapsedRealtime() - lastAutoRestoreAttemptMs >= AUTO_RESTORE_COOLDOWN_MS)

        if (canAttemptAutoRestore) {
            lastAutoRestoreAttemptMs = SystemClock.elapsedRealtime()
            val restored = restoreAccessibilityService(
                context = appContext,
                bounceIfAlreadyListed = enabledInSettings && !isBound,
                reason = reason
            )
            if (restored) {
                delay(1_500L)
                if (AdbConnectionManager.isAccessibilityServiceEnabled(appContext) &&
                    WirelessAdbAccessibilityService.isConnected
                ) {
                    cancelAccessibilityAlertNotification(appContext)
                    return@withContext AccessibilityHealthStatus.RESTORED
                }
            }
        }

        val status = if (!enabledInSettings) {
            AccessibilityHealthStatus.DISABLED
        } else {
            AccessibilityHealthStatus.NOT_RUNNING
        }

        AdbLogStore.logError(
            appContext,
            "Accessibility",
            "monitor ($reason)",
            when (status) {
                AccessibilityHealthStatus.DISABLED ->
                    "Accessibility service is disabled in Android settings."
                else ->
                    "Accessibility service is enabled in settings, but not currently bound/running."
            },
            exitCode = 1
        )

        if (isMonitorAccessibilityEnabled(appContext)) {
            postAccessibilityAlertNotification(appContext, status)
        }
        status
    }

    suspend fun restoreAccessibilityService(
        context: Context,
        bounceIfAlreadyListed: Boolean = false,
        reason: String = "manual"
    ): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!AdbConnectionManager.hasWriteSecureSettings(appContext)) {
            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "restore ($reason)",
                "Cannot auto-restore Accessibility Service: WRITE_SECURE_SETTINGS not granted."
            )
            return@withContext false
        }

        val component = ComponentName(appContext, WirelessAdbAccessibilityService::class.java)
        val fullFlat = component.flattenToString()
        val shortFlat = component.flattenToShortString()

        runCatching {
            val cr = appContext.contentResolver
            val existingRaw = Settings.Secure.getString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val others = existingRaw
                .split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(fullFlat, ignoreCase = true) && !it.equals(shortFlat, ignoreCase = true) }

            if (bounceIfAlreadyListed) {
                Settings.Secure.putString(
                    cr,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    others.joinToString(":")
                )
                delay(400L)
            }

            val updated = (others + fullFlat).joinToString(":")
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, updated)
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)

            AdbLogStore.logInfo(
                appContext,
                "Accessibility",
                "restore ($reason)",
                "Re-enabled $fullFlat via WRITE_SECURE_SETTINGS.",
                exitCode = 0
            )
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed restoring Accessibility Service: ${err.message}")
            AdbLogStore.logError(
                appContext,
                "Accessibility",
                "restore ($reason)",
                "Failed auto-restoring Accessibility Service: ${err.message ?: err.javaClass.simpleName}"
            )
        }.getOrDefault(false)
    }

    private fun postAccessibilityAlertNotification(
        appContext: Context,
        status: AccessibilityHealthStatus
    ) {
        if (!AdbConnectionManager.hasNotificationPermission(appContext)) return
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                A11Y_MONITOR_CHANNEL_ID,
                "Accessibility Service Monitor",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when the Auto TCP/IP 5555 Accessibility Service stops or is disabled."
            }
        )

        val settingsIntent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val settingsPi = PendingIntent.getActivity(
            appContext,
            REQ_OPEN_A11Y_SETTINGS,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (status == AccessibilityHealthStatus.DISABLED) {
            "Accessibility Service disabled"
        } else {
            "Accessibility Service not running"
        }
        val body = if (status == AccessibilityHealthStatus.DISABLED) {
            "Auto TCP/IP Wireless Debugging Helper was turned off. USB debugging guard and auto-allow prompts are paused."
        } else {
            "Auto TCP/IP Wireless Debugging Helper is enabled in Settings but not bound. Tap to restore or open Settings."
        }

        val builder = NotificationCompat.Builder(appContext, A11Y_MONITOR_CHANNEL_ID)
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
                REQ_RESTORE_A11Y_NOW,
                restoreIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_menu_rotate, "Restore Now", restorePi)
        }

        nm.notify(A11Y_MONITOR_NOTIFICATION_ID, builder.build())
    }

    fun cancelAccessibilityAlertNotification(context: Context) {
        val nm = context.applicationContext.getSystemService(NotificationManager::class.java)
        nm?.cancel(A11Y_MONITOR_NOTIFICATION_ID)
    }
}
