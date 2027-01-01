package anu.autotcpip.guard

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AdbLogStore
import anu.autotcpip.AppPrefs
import anu.autotcpip.DebuggingGuardManager
import anu.autotcpip.EnableTcpipWorker
import anu.autotcpip.WifiNetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale

internal object UsbDebugAppGuardController {

    private const val LOG_SOURCE = "DebugGuard"
    private const val BACKGROUND_REENABLE_DEBOUNCE_MS = 700L
    private const val GUARD_DISABLE_COOLDOWN_MS = 1_500L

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

    private val jobLock = Any()

    @Volatile
    private var accessibilityServiceRef: WeakReference<AccessibilityService>? = null

    @Volatile
    private var cachedDefaultImePackage: String? = null

    @Volatile
    private var lastGuardedTriggerPkg: String? = null

    @Volatile
    private var lastGuardedTriggerMs: Long = 0L

    @Volatile
    var activeGuardedPackage: String? = null
        private set

    @Volatile
    var lastGuardedBeforeScreenOff: String? = null
        private set

    private var pendingBackgroundReenableJob: Job? = null
    private var pendingGuardDisableJob: Job? = null

    fun attachAccessibilityService(service: AccessibilityService?) {
        accessibilityServiceRef = service?.let { WeakReference(it) }
    }

    fun onAccessibilityServiceDisconnected() {
        accessibilityServiceRef = null
        activeGuardedPackage = null
    }

    fun resetGuardTriggerCooldown() {
        lastGuardedTriggerPkg = null
        lastGuardedTriggerMs = 0L
    }

    fun clearGuardStateOnFeatureDisabled() {
        activeGuardedPackage = null
        lastGuardedBeforeScreenOff = null
        resetGuardTriggerCooldown()
        synchronized(jobLock) {
            pendingGuardDisableJob?.cancel()
            pendingBackgroundReenableJob?.cancel()
        }
    }

    fun onScreenOff() {
        lastGuardedBeforeScreenOff = activeGuardedPackage
        activeGuardedPackage = null
        resetGuardTriggerCooldown()
        synchronized(jobLock) {
            pendingGuardDisableJob?.cancel()
            pendingBackgroundReenableJob?.cancel()
        }
    }

    fun consumeLastGuardedBeforeScreenOff(): String? {
        val value = lastGuardedBeforeScreenOff
        lastGuardedBeforeScreenOff = null
        return value
    }

    fun refreshCachedDefaultIme(appContext: Context) {
        cachedDefaultImePackage = runCatching {
            Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.DEFAULT_INPUT_METHOD
            )?.substringBefore('/')?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    fun currentForegroundPackageFromService(): String? {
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

    fun getActiveGuardedForegroundPackage(context: Context): String? {
        val appContext = context.applicationContext
        if (!DebuggingGuardPrefs.isDisableUsbDebugForSelectedAppsEnabled(appContext)) return null
        val guarded = DebuggingGuardPrefs.getUsbDebugGuardPackages(appContext)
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

    fun onAccessibilityEvent(
        context: Context,
        event: AccessibilityEvent,
        guardScope: CoroutineScope,
        onCancelScreenOffReenable: () -> Unit
    ) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val appContext = context.applicationContext
        if (!DebuggingGuardPrefs.isDisableUsbDebugForSelectedAppsEnabled(appContext)) return

        val pkg = event.packageName?.toString()?.trim().orEmpty()
        if (pkg.isEmpty()) return

        val guarded = DebuggingGuardPrefs.getUsbDebugGuardPackages(appContext)
        if (pkg in guarded && pkg != appContext.packageName) {
            triggerGuardDisableForPackage(
                appContext = appContext,
                pkg = pkg,
                reason = "app-opened:$pkg",
                guardScope = guardScope,
                onCancelScreenOffReenable = onCancelScreenOffReenable
            )
            return
        }

        val disabledByGuard = DebuggingGuardPrefs.isUsbDebugDisabledByGuard(appContext)
        if (activeGuardedPackage == null && lastGuardedBeforeScreenOff == null && !disabledByGuard) {
            return
        }

        if (isTransientWindowEvent(event, pkg)) return

        activeGuardedPackage = null
        lastGuardedBeforeScreenOff = null
        resetGuardTriggerCooldown()
        synchronized(jobLock) {
            pendingGuardDisableJob?.cancel()
        }

        if (!disabledByGuard || !DebuggingGuardPrefs.isReenableUsbDebugOnAppBackgroundEnabled(appContext)) {
            return
        }

        synchronized(jobLock) {
            pendingBackgroundReenableJob?.cancel()
            pendingBackgroundReenableJob = guardScope.launch {
                delay(BACKGROUND_REENABLE_DEBOUNCE_MS)
                if (activeGuardedPackage != null) return@launch
                if (!DebuggingGuardPrefs.isReenableUsbDebugOnAppBackgroundEnabled(appContext)) return@launch
                if (!DebuggingGuardPrefs.isUsbDebugDisabledByGuard(appContext)) return@launch

                val liveRootPkg = currentForegroundPackageFromService()
                if (!liveRootPkg.isNullOrEmpty() && liveRootPkg in DebuggingGuardPrefs.getUsbDebugGuardPackages(appContext)) {
                    activeGuardedPackage = liveRootPkg
                    return@launch
                }

                if (DebuggingSettingsController.isUsbDebuggingEnabled(appContext)) {
                    DebuggingGuardPrefs.setUsbDebugDisabledByGuard(appContext, false)
                    return@launch
                }
                val res = DebuggingGuardManager.setUsbDebuggingEnabled(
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
    }

    fun triggerGuardDisableForPackage(
        appContext: Context,
        pkg: String,
        reason: String,
        guardScope: CoroutineScope,
        onCancelScreenOffReenable: () -> Unit
    ) {
        synchronized(jobLock) {
            pendingBackgroundReenableJob?.cancel()
        }
        onCancelScreenOffReenable()
        activeGuardedPackage = pkg

        val now = SystemClock.elapsedRealtime()
        if (pkg == lastGuardedTriggerPkg && now - lastGuardedTriggerMs < GUARD_DISABLE_COOLDOWN_MS) {
            return
        }
        if (!DebuggingSettingsController.isUsbDebuggingEnabled(appContext)) {
            return
        }
        lastGuardedTriggerPkg = pkg
        lastGuardedTriggerMs = now

        synchronized(jobLock) {
            pendingGuardDisableJob?.cancel()
            pendingGuardDisableJob = guardScope.launch {
                if (activeGuardedPackage != pkg) return@launch
                val res = DebuggingGuardManager.setUsbDebuggingEnabled(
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
    }

    suspend fun restoreTcpipIfConfigured(appContext: Context) {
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
        if (isTransientPackage(pkg)) return true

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

        return isTransientWindowType(event)
    }
}
