package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import anu.autotcpip.guard.AccessibilityAutoManager
import anu.autotcpip.guard.DebuggingGuardPrefs
import anu.autotcpip.guard.DebuggingSettingsController
import anu.autotcpip.guard.UsbDebugAppGuardController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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

    private const val AUTH_TIMEOUT_DEBOUNCE_MS = 500L
    private const val BROADCAST_SYNC_TIMEOUT_MS = 8_000L

    private val AUTH_TIMEOUT_SETTING_KEYS = setOf(
        DebuggingSettingsController.SETTING_ADB_AUTH_TIMEOUT,
        Settings.Global.ADB_ENABLED,
        DebuggingSettingsController.SETTING_ADB_WIFI_ENABLED,
        Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
    )

    private val ACCESSIBILITY_SETTING_KEYS = setOf(
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        Settings.Secure.ACCESSIBILITY_ENABLED
    )

    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val observerLock = Any()
    private val jobLock = Any()
    private val tcpipPromptAssistActive = AtomicBoolean(false)

    private var registeredObserver: ContentObserver? = null
    private var registeredObserverMask: Int = 0
    private var registeredScreenReceiver: BroadcastReceiver? = null
    private var registeredScreenReceiverMask: Int = 0

    private const val OBS_AUTH_TIMEOUT = 1 shl 0
    private const val OBS_ACCESSIBILITY = 1 shl 1
    private const val OBS_IME = 1 shl 2
    private const val RCV_SCREEN_OFF = 1 shl 0
    private const val RCV_USER_PRESENT = 1 shl 1

    private var pendingAccessibilitySyncJob: Job? = null
    private var pendingAuthTimeoutJob: Job? = null
    private var pendingScreenOffReenableJob: Job? = null
    private var pendingUnlockGuardJob: Job? = null

    private fun cancelScreenOffReenableJob() {
        synchronized(jobLock) {
            pendingScreenOffReenableJob?.cancel()
        }
    }

    private fun computeDesiredObserverMask(appContext: Context): Int {
        var mask = 0
        if (isAutoDisableAuthTimeoutEnabled(appContext)) mask = mask or OBS_AUTH_TIMEOUT
        if (isAutoManageAccessibilityEnabled(appContext)) mask = mask or OBS_ACCESSIBILITY
        if (isDisableUsbDebugForSelectedAppsEnabled(appContext) && getUsbDebugGuardPackages(appContext).isNotEmpty()) {
            mask = mask or OBS_IME
        }
        return mask
    }

    private fun computeDesiredScreenReceiverMask(appContext: Context): Int {
        var mask = 0
        val guardOn = isDisableUsbDebugForSelectedAppsEnabled(appContext)
        val screenOffOn = isReenableUsbDebugOnScreenOffEnabled(appContext)
        if (guardOn || screenOffOn) {
            mask = mask or RCV_SCREEN_OFF
        }
        if (guardOn || isAutoDisableAuthTimeoutEnabled(appContext) || isAutoManageAccessibilityEnabled(appContext)) {
            mask = mask or RCV_USER_PRESENT
        }
        return mask
    }

    fun needsBootOrUpdateSync(context: Context): Boolean {
        val appContext = context.applicationContext
        return isAutoDisableAuthTimeoutEnabled(appContext) ||
            isAutoManageAccessibilityEnabled(appContext)
    }

    suspend fun awaitAccessibilityConnected(timeoutMs: Long): Boolean =
        AccessibilityAutoManager.awaitAccessibilityConnected(timeoutMs)

    // --- Preferences ---

    fun isAutoDisableAuthTimeoutEnabled(context: Context): Boolean =
        DebuggingGuardPrefs.isAutoDisableAuthTimeoutEnabled(context)

    fun setAutoDisableAuthTimeoutEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        DebuggingGuardPrefs.setAutoDisableAuthTimeoutEnabled(appContext, enabled)
        ensureStarted(appContext)
        if (enabled) {
            scheduleDebouncedAuthTimeoutCheck(appContext, "option-enabled", delayMs = 0L)
        }
    }

    fun isDisableUsbDebugForSelectedAppsEnabled(context: Context): Boolean =
        DebuggingGuardPrefs.isDisableUsbDebugForSelectedAppsEnabled(context)

    fun setDisableUsbDebugForSelectedAppsEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        DebuggingGuardPrefs.setDisableUsbDebugForSelectedApps(appContext, enabled)
        if (enabled) {
            ensureStarted(appContext)
            WirelessAdbAccessibilityService.refreshConfiguration()
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "usb-guard-enabled", bypassCooldown = true)
            }
        } else {
            UsbDebugAppGuardController.clearGuardStateOnFeatureDisabled()
            synchronized(jobLock) {
                pendingUnlockGuardJob?.cancel()
            }
            WirelessAdbAccessibilityService.refreshConfiguration()
            ensureStarted(appContext)
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "usb-guard-disabled", bypassCooldown = true)
            }
        }
    }

    fun getUsbDebugGuardPackages(context: Context): Set<String> =
        DebuggingGuardPrefs.getUsbDebugGuardPackages(context)

    fun setUsbDebugGuardPackages(context: Context, packages: Set<String>) {
        val appContext = context.applicationContext
        DebuggingGuardPrefs.setUsbDebugGuardPackages(appContext, packages)
        ensureStarted(appContext)
        WirelessAdbAccessibilityService.refreshConfiguration()
        if (isAutoManageAccessibilityEnabled(appContext)) {
            guardScope.launch {
                syncAccessibilityServiceState(appContext, "guard-packages-updated", bypassCooldown = true)
            }
        }
    }

    fun isReenableUsbDebugOnAppBackgroundEnabled(context: Context): Boolean =
        DebuggingGuardPrefs.isReenableUsbDebugOnAppBackgroundEnabled(context)

    fun setReenableUsbDebugOnAppBackgroundEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        DebuggingGuardPrefs.setReenableUsbDebugOnAppBackgroundEnabled(appContext, enabled)
        ensureStarted(appContext)
    }

    fun isReenableUsbDebugOnScreenOffEnabled(context: Context): Boolean =
        DebuggingGuardPrefs.isReenableUsbDebugOnScreenOffEnabled(context)

    fun setReenableUsbDebugOnScreenOffEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        DebuggingGuardPrefs.setReenableUsbDebugOnScreenOffEnabled(appContext, enabled)
        if (!enabled) {
            cancelScreenOffReenableJob()
        }
        ensureStarted(appContext)
    }

    fun isUsbDebugDisabledByGuard(context: Context): Boolean =
        DebuggingGuardPrefs.isUsbDebugDisabledByGuard(context)

    internal fun onUsbDebuggingReenabledExternally(context: Context) {
        UsbDebugAppGuardController.resetGuardTriggerCooldown()
        DebuggingGuardPrefs.setUsbDebugDisabledByGuard(context.applicationContext, false)
    }

    fun getActiveGuardedForegroundPackage(context: Context): String? =
        UsbDebugAppGuardController.getActiveGuardedForegroundPackage(context)

    fun isAutoManageAccessibilityEnabled(context: Context): Boolean =
        DebuggingGuardPrefs.isAutoManageAccessibilityEnabled(context)

    fun setAutoManageAccessibilityEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        DebuggingGuardPrefs.setAutoManageAccessibilityEnabled(appContext, enabled)
        ensureStarted(appContext)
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

    fun isDeveloperOptionsEnabled(context: Context): Boolean =
        DebuggingSettingsController.isDeveloperOptionsEnabled(context)

    fun isUsbDebuggingEnabled(context: Context): Boolean =
        DebuggingSettingsController.isUsbDebuggingEnabled(context)

    fun isWirelessDebuggingEnabled(context: Context): Boolean =
        DebuggingSettingsController.isWirelessDebuggingEnabled(context)

    fun getAdbAuthTimeoutMs(context: Context): Long =
        DebuggingSettingsController.getAdbAuthTimeoutMs(context)

    fun isAdbAuthTimeoutDisabled(context: Context): Boolean =
        DebuggingSettingsController.isAdbAuthTimeoutDisabled(context)

    fun formatAdbAuthTimeout(context: Context): String =
        DebuggingSettingsController.formatAdbAuthTimeout(context)

    // --- Lifecycle & Dynamic Event Observers ---

    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        val desiredObsMask = computeDesiredObserverMask(appContext)
        val desiredRcvMask = computeDesiredScreenReceiverMask(appContext)
        synchronized(observerLock) {
            if (desiredObsMask != registeredObserverMask) {
                unregisterSettingsObserverLocked(appContext)
                if (desiredObsMask != 0) {
                    if ((desiredObsMask and OBS_IME) != 0) {
                        guardScope.launch { UsbDebugAppGuardController.refreshCachedDefaultIme(appContext) }
                    }
                    registerSettingsObserversLocked(appContext, desiredObsMask)
                }
            }
            if (desiredRcvMask != registeredScreenReceiverMask) {
                unregisterScreenReceiverLocked(appContext)
                if (desiredRcvMask != 0) {
                    registerScreenStateReceiverLocked(appContext, desiredRcvMask)
                }
            }
        }
    }

    fun onBootCompleted(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult? = null
    ) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        if (!needsBootOrUpdateSync(appContext)) {
            pendingResult?.finish()
            return
        }
        guardScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_SYNC_TIMEOUT_MS) {
                    if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "boot")
                    }
                    if (isAutoManageAccessibilityEnabled(appContext)) {
                        delay(3_000L)
                        syncAccessibilityServiceState(appContext, "boot", bypassCooldown = true)
                    }
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    fun onAppUpdated(
        context: Context,
        pendingResult: BroadcastReceiver.PendingResult? = null
    ) {
        val appContext = context.applicationContext
        ensureStarted(appContext)
        if (!needsBootOrUpdateSync(appContext)) {
            pendingResult?.finish()
            return
        }
        guardScope.launch {
            try {
                withTimeoutOrNull(BROADCAST_SYNC_TIMEOUT_MS) {
                    if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                        enforceDisableAuthTimeoutIfNeeded(appContext, "package-replaced")
                    }
                    if (isAutoManageAccessibilityEnabled(appContext)) {
                        syncAccessibilityServiceState(appContext, "package-replaced", bypassCooldown = true)
                    }
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    fun onAccessibilityServiceConnected(context: Context) {
        UsbDebugAppGuardController.attachAccessibilityService(context as? AccessibilityService)
        AccessibilityAutoManager.markConnected(true)
        val appContext = context.applicationContext
        ensureStarted(appContext)
        synchronized(jobLock) {
            pendingAccessibilitySyncJob?.cancel()
        }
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
        UsbDebugAppGuardController.onAccessibilityServiceDisconnected()
        AccessibilityAutoManager.markConnected(false)
        val appContext = context.applicationContext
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

    fun onAccessibilityEvent(context: Context, event: AccessibilityEvent) {
        UsbDebugAppGuardController.onAccessibilityEvent(
            context = context,
            event = event,
            guardScope = guardScope,
            onCancelScreenOffReenable = ::cancelScreenOffReenableJob
        )
    }

    private fun registerSettingsObserversLocked(appContext: Context, mask: Int) {
        val cr = appContext.contentResolver
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val key = uri?.lastPathSegment.orEmpty()
                if (key == Settings.Secure.DEFAULT_INPUT_METHOD) {
                    UsbDebugAppGuardController.refreshCachedDefaultIme(appContext)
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

        val uris = buildList {
            if ((mask and OBS_AUTH_TIMEOUT) != 0) {
                add(Settings.Global.getUriFor(DebuggingSettingsController.SETTING_ADB_AUTH_TIMEOUT))
                add(Settings.Global.getUriFor(Settings.Global.ADB_ENABLED))
                add(Settings.Global.getUriFor(DebuggingSettingsController.SETTING_ADB_WIFI_ENABLED))
                add(Settings.Global.getUriFor(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED))
            }
            if ((mask and OBS_ACCESSIBILITY) != 0) {
                add(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
                add(Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED))
            }
            if ((mask and OBS_IME) != 0) {
                add(Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD))
            }
        }
        var anyRegistered = false
        for (u in uris) {
            runCatching {
                cr.registerContentObserver(u, false, observer)
                anyRegistered = true
            }.onFailure {
                Log.w(TAG, "Failed registering observer for $u: ${it.message}")
            }
        }
        if (anyRegistered) {
            registeredObserver = observer
            registeredObserverMask = mask
        }
    }

    private fun registerScreenStateReceiverLocked(appContext: Context, mask: Int) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        UsbDebugAppGuardController.onScreenOff()
                        synchronized(jobLock) {
                            pendingUnlockGuardJob?.cancel()
                        }
                        if (isReenableUsbDebugOnScreenOffEnabled(appContext) &&
                            AdbConnectionManager.hasWriteSecureSettings(appContext) &&
                            isDeveloperOptionsEnabled(appContext) &&
                            !isUsbDebuggingEnabled(appContext)
                        ) {
                            val pendingResult = goAsync()
                            synchronized(jobLock) {
                                pendingScreenOffReenableJob?.cancel()
                                pendingScreenOffReenableJob = guardScope.launch {
                                    try {
                                        withTimeoutOrNull(5_000L) {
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
                                                UsbDebugAppGuardController.restoreTcpipIfConfigured(appContext)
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
                                    } finally {
                                        runCatching { pendingResult.finish() }
                                    }
                                }
                            }
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        val needUnlockWork = isAutoDisableAuthTimeoutEnabled(appContext) ||
                            isAutoManageAccessibilityEnabled(appContext) ||
                            isDisableUsbDebugForSelectedAppsEnabled(appContext)
                        if (!needUnlockWork) {
                            synchronized(jobLock) {
                                pendingScreenOffReenableJob?.cancel()
                                pendingUnlockGuardJob?.cancel()
                            }
                            return
                        }
                        val pendingResult = goAsync()
                        synchronized(jobLock) {
                            pendingScreenOffReenableJob?.cancel()
                            pendingUnlockGuardJob?.cancel()
                            pendingUnlockGuardJob = guardScope.launch {
                                try {
                                    withTimeoutOrNull(5_000L) {
                                        if (isAutoDisableAuthTimeoutEnabled(appContext)) {
                                            enforceDisableAuthTimeoutIfNeeded(appContext, "screen-unlocked")
                                        }
                                        if (isAutoManageAccessibilityEnabled(appContext)) {
                                            syncAccessibilityServiceState(appContext, "screen-unlocked")
                                        }
                                        if (isDisableUsbDebugForSelectedAppsEnabled(appContext)) {
                                            delay(350L)
                                            val guarded = getUsbDebugGuardPackages(appContext)
                                            val activePkg = UsbDebugAppGuardController.currentForegroundPackageFromService()
                                                ?: UsbDebugAppGuardController.consumeLastGuardedBeforeScreenOff()
                                            UsbDebugAppGuardController.consumeLastGuardedBeforeScreenOff()
                                            if (!activePkg.isNullOrEmpty() && activePkg in guarded) {
                                                UsbDebugAppGuardController.triggerGuardDisableForPackage(
                                                    appContext = appContext,
                                                    pkg = activePkg,
                                                    reason = "screen-unlocked:$activePkg",
                                                    guardScope = guardScope,
                                                    onCancelScreenOffReenable = ::cancelScreenOffReenableJob
                                                )
                                            }
                                        }
                                    }
                                } finally {
                                    runCatching { pendingResult.finish() }
                                }
                            }
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            if ((mask and RCV_SCREEN_OFF) != 0) addAction(Intent.ACTION_SCREEN_OFF)
            if ((mask and RCV_USER_PRESENT) != 0) addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            registeredScreenReceiver = receiver
            registeredScreenReceiverMask = mask
        }.onFailure {
            Log.w(TAG, "Failed registering screen receiver: ${it.message}")
        }
    }

    private fun unregisterSettingsObserverLocked(appContext: Context) {
        registeredObserver?.let { obs ->
            runCatching { appContext.contentResolver.unregisterContentObserver(obs) }
            registeredObserver = null
        }
        registeredObserverMask = 0
    }

    private fun unregisterScreenReceiverLocked(appContext: Context) {
        registeredScreenReceiver?.let { rcv ->
            runCatching { appContext.unregisterReceiver(rcv) }
            registeredScreenReceiver = null
        }
        registeredScreenReceiverMask = 0
    }

    private fun scheduleDebouncedAuthTimeoutCheck(
        appContext: Context,
        reason: String,
        delayMs: Long = AUTH_TIMEOUT_DEBOUNCE_MS
    ) {
        synchronized(jobLock) {
            pendingAuthTimeoutJob?.cancel()
            pendingAuthTimeoutJob = guardScope.launch {
                if (delayMs > 0L) delay(delayMs)
                enforceDisableAuthTimeoutIfNeeded(appContext, reason)
            }
        }
    }

    private fun scheduleDebouncedAccessibilitySync(
        appContext: Context,
        reason: String,
        delayMs: Long
    ) {
        synchronized(jobLock) {
            pendingAccessibilitySyncJob?.cancel()
            pendingAccessibilitySyncJob = guardScope.launch {
                delay(delayMs)
                syncAccessibilityServiceState(appContext, reason)
            }
        }
    }

    // --- Toggle Actions ---

    suspend fun setDeveloperOptionsEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = DebuggingSettingsController.setDeveloperOptionsEnabled(context, enable)

    suspend fun setUsbDebuggingEnabled(
        context: Context,
        enable: Boolean,
        triggeredByGuard: Boolean = false,
        reason: String = "manual"
    ): ToggleActionResult = DebuggingSettingsController.setUsbDebuggingEnabled(
        context = context,
        enable = enable,
        triggeredByGuard = triggeredByGuard,
        reason = reason,
        onResetGuardTriggerCooldown = UsbDebugAppGuardController::resetGuardTriggerCooldown
    )

    suspend fun setWirelessDebuggingEnabled(
        context: Context,
        enable: Boolean
    ): ToggleActionResult = DebuggingSettingsController.setWirelessDebuggingEnabled(context, enable)

    suspend fun disableAdbAuthTimeoutNow(
        context: Context,
        reason: String = "manual"
    ): ToggleActionResult = DebuggingSettingsController.disableAdbAuthTimeoutNow(context, reason)

    suspend fun enforceDisableAuthTimeoutIfNeeded(
        context: Context,
        reason: String
    ): Boolean = DebuggingSettingsController.enforceDisableAuthTimeoutIfNeeded(context, reason)

    // --- On-Demand Accessibility Service Management ---

    suspend fun syncAccessibilityServiceState(
        context: Context,
        reason: String,
        bypassCooldown: Boolean = false
    ): AccessibilitySyncStatus = AccessibilityAutoManager.syncAccessibilityServiceState(
        context = context,
        reason = reason,
        bypassCooldown = bypassCooldown,
        isServiceNeeded = ::isAccessibilityServiceNeeded
    )

    fun cancelAccessibilityAlertNotification(context: Context) {
        AccessibilityAutoManager.cancelAccessibilityAlertNotification(context)
    }
}
