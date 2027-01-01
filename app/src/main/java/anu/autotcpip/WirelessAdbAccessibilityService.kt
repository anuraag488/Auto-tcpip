package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import anu.autotcpip.accessibility.A11yNodeHelpers
import anu.autotcpip.accessibility.AutoPairingStateMachine
import anu.autotcpip.accessibility.LocalizedA11yLabelsLoader
import anu.autotcpip.accessibility.WirelessNetworkPromptHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

class WirelessAdbAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val labelsLoader = LocalizedA11yLabelsLoader()

    private var lastPromptWindowStateAtMs: Long = 0L
    private val isPairingRunning = AtomicBoolean(false)
    private val disconnectedNotified = AtomicBoolean(false)
    private var activePairingJob: Job? = null

    private val promptHandler: WirelessNetworkPromptHandler by lazy {
        WirelessNetworkPromptHandler(
            service = this,
            mainHandler = mainHandler,
            getLabels = { labelsLoader.get(this) },
            isServiceConnected = { isConnected },
            scheduleAutoPairingCheck = ::scheduleAutoPairingCheck
        )
    }

    private val pairingStateMachine: AutoPairingStateMachine by lazy {
        AutoPairingStateMachine(
            service = this,
            getLabels = { labelsLoader.get(this) },
            isPairingRunning = { isPairingRunning.get() },
            scheduleAutoPairingCheck = ::scheduleAutoPairingCheck,
            scheduleSessionTimeoutCleanup = ::scheduleSessionTimeoutCleanup,
            onPairingDialogDetected = { info ->
                mainHandler.removeCallbacks(pendingNavScanRunnable)
                startBackgroundPairing(info.host, info.port, info.code)
            }
        )
    }

    private val sessionTimeoutRunnable = Runnable {
        if (!AppPrefs.isAutoPairingActive(this) && !isPairingRunning.get()) {
            AppNotifications.cancelAutoPairingNotification(this)
        }
    }

    private val pendingPromptRetryRunnable = Runnable {
        if (!isConnected) return@Runnable
        if (!AppPrefs.isAutoAllowDialogEnabled(this) &&
            !AppPrefs.isAutoPairingActive(this)
        ) {
            return@Runnable
        }
        val snapshot = A11yNodeHelpers.collectRelevantWindowNodes(this)
        try {
            for (windowNodes in snapshot.windowNodeLists) {
                if (promptHandler.isWirelessDebuggingNetworkPrompt(windowNodes)) {
                    promptHandler.handleNetworkAllowPrompt(
                        windowNodes,
                        allowDuringActivePairing = AppPrefs.isAutoPairingActive(this)
                    )
                    return@Runnable
                }
            }
        } finally {
            snapshot.recycleCompat()
        }
    }

    private val pendingNavScanRunnable = Runnable {
        if (!AppPrefs.isAutoPairingActive(this)) {
            if (!isPairingRunning.get()) {
                AppNotifications.cancelAutoPairingNotification(this)
            }
            return@Runnable
        }

        val snapshot = A11yNodeHelpers.collectRelevantWindowNodes(this)
        try {
            for (windowNodes in snapshot.windowNodeLists) {
                if (promptHandler.isWirelessDebuggingNetworkPrompt(windowNodes)) {
                    promptHandler.handleNetworkAllowPrompt(windowNodes, allowDuringActivePairing = true)
                    return@Runnable
                }
            }

            if (snapshot.activeSettingsNodes != null) {
                pairingStateMachine.onSettingsScreenNodes(snapshot.activeSettingsNodes)
            }
        } finally {
            snapshot.recycleCompat()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        disconnectedNotified.set(false)
        instanceRef = WeakReference(this)
        isConnected = true
        DebuggingGuardManager.onAccessibilityServiceConnected(this)
        refreshServiceConfiguration()
        serviceScope.launch { labelsLoader.reload(this@WirelessAdbAccessibilityService) }
        Log.i(TAG, "WirelessAdbAccessibilityService connected")
        if (AutoTcpipApp.isUiOpen) {
            mainHandler.post {
                Toast.makeText(
                    applicationContext,
                    "Auto TCP/IP Accessibility Helper enabled",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        serviceScope.launch { labelsLoader.reload(this@WirelessAdbAccessibilityService) }
    }

    private fun refreshServiceConfiguration() {
        val info = runCatching { serviceInfo }.getOrNull() ?: return
        val autoPairing = AppPrefs.isAutoPairingActive(this)
        val autoAllow = AppPrefs.isAutoAllowDialogEnabled(this)
        val guardActive = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(this) &&
            DebuggingGuardManager.getUsbDebugGuardPackages(this).isNotEmpty()

        when {
            autoPairing -> {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                info.packageNames = if (guardActive) {
                    null
                } else {
                    arrayOf(LocalizedA11yLabelsLoader.PKG_SYSTEMUI, LocalizedA11yLabelsLoader.PKG_SETTINGS)
                }
                info.flags = AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                info.notificationTimeout = 100L
            }
            guardActive -> {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                info.packageNames = null
                info.flags = AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    (if (autoAllow) AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS else 0)
                info.notificationTimeout = 150L
            }
            else -> {
                info.eventTypes = if (autoAllow) {
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                } else {
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                }
                info.packageNames = arrayOf(
                    LocalizedA11yLabelsLoader.PKG_SYSTEMUI,
                    LocalizedA11yLabelsLoader.PKG_SETTINGS
                )
                info.flags = AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                info.notificationTimeout = 120L
            }
        }
        runCatching { serviceInfo = info }
            .onFailure { Log.w(TAG, "Failed updating AccessibilityServiceInfo: ${it.message}") }
    }

    private fun scheduleAutoPairingCheck(delayMs: Long) {
        mainHandler.removeCallbacks(pendingNavScanRunnable)
        mainHandler.postDelayed(pendingNavScanRunnable, delayMs)
    }

    private fun scheduleSessionTimeoutCleanup(deadlineMs: Long) {
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        mainHandler.postDelayed(sessionTimeoutRunnable, remaining + 300L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.let { DebuggingGuardManager.onAccessibilityEvent(applicationContext, it) }
        if (event == null) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg != LocalizedA11yLabelsLoader.PKG_SYSTEMUI &&
            pkg != LocalizedA11yLabelsLoader.PKG_SETTINGS
        ) {
            return
        }

        val autoPairingActive = AppPrefs.isAutoPairingActive(this)
        val autoAllowEnabled = AppPrefs.isAutoAllowDialogEnabled(this)
        if (!autoPairingActive && !autoAllowEnabled) return

        if (!autoPairingActive) {
            if (pkg == LocalizedA11yLabelsLoader.PKG_SYSTEMUI &&
                A11yNodeHelpers.isIgnoredSystemUiChromeEvent(event)
            ) {
                return
            }
            val now = SystemClock.elapsedRealtime()
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    lastPromptWindowStateAtMs = now
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                    if (now - lastPromptWindowStateAtMs > PROMPT_CONTENT_WINDOW_MS) {
                        return
                    }
                }
                else -> return
            }
        }

        val snapshot = A11yNodeHelpers.collectRelevantWindowNodes(this)
        try {
            for (windowNodes in snapshot.windowNodeLists) {
                if (promptHandler.isWirelessDebuggingNetworkPrompt(windowNodes)) {
                    promptHandler.handleNetworkAllowPrompt(
                        windowNodes,
                        allowDuringActivePairing = autoPairingActive
                    )
                    return
                }
            }

            if (!autoPairingActive && autoAllowEnabled &&
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                mainHandler.removeCallbacks(pendingPromptRetryRunnable)
                mainHandler.postDelayed(pendingPromptRetryRunnable, 350L)
            }

            if (autoPairingActive && snapshot.activeSettingsNodes != null) {
                pairingStateMachine.onSettingsScreenNodes(snapshot.activeSettingsNodes)
            }
        } finally {
            snapshot.recycleCompat()
        }
    }

    private fun startBackgroundPairing(host: String, port: Int, code: String) {
        if (!isPairingRunning.compareAndSet(false, true)) return

        Log.i(TAG, "Detected pairing dialog ($host:$port). Starting automated pairing...")
        AppNotifications.showAutoPairingNotification(
            this,
            "Pairing with $host:$port..."
        )

        activePairingJob = serviceScope.launch {
            try {
                LocalAdbCommandRunner.withExclusiveAdbAccess(applicationContext) {
                    var paired = AdbConnectionManager.pairWithTimeout(applicationContext, host, port, code)
                    if (!paired && host != "127.0.0.1") {
                        paired = AdbConnectionManager.pairWithTimeout(applicationContext, "127.0.0.1", port, code)
                    }

                    if (!paired) {
                        val msg = "Auto-pairing failed on $host:$port."
                        AppPrefs.setLastAccessibilityAction(applicationContext, msg)
                        AppNotifications.postStatusNotification(
                            applicationContext,
                            "Auto-pairing failed",
                            msg
                        )
                        return@withExclusiveAdbAccess
                    }

                    AppPrefs.setPaired(applicationContext, true)
                    AppNotifications.showAutoPairingNotification(
                        applicationContext,
                        "Paired! Granting permissions and setting adb timeout..."
                    )

                    val setup = AdbConnectionManager.applyPostPairingSetup(applicationContext)
                    val summary = "Auto-paired: ${setup.detail}"
                    AppPrefs.setLastAccessibilityAction(applicationContext, summary)
                    AppNotifications.postStatusNotification(
                        applicationContext,
                        "Auto-pairing successful",
                        setup.detail
                    )

                    runCatching {
                        val returnIntent = Intent(applicationContext, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                        startActivity(returnIntent)
                    }
                }
            } catch (e: CancellationException) {
                Log.i(TAG, "Auto-pairing job cancelled.")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Auto-pairing error", e)
                val msg = "Auto-pairing error: ${e.message ?: "Unknown error"}"
                AppPrefs.setLastAccessibilityAction(applicationContext, msg)
                AppNotifications.postStatusNotification(
                    applicationContext,
                    "Auto-pairing error",
                    msg
                )
            } finally {
                AppPrefs.stopAutoPairingSession(applicationContext)
                AppNotifications.cancelAutoPairingNotification(applicationContext)
                isPairingRunning.set(false)
            }
        }
    }

    private fun cancelPairingInternal() {
        mainHandler.removeCallbacks(pendingNavScanRunnable)
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        activePairingJob?.cancel()
        activePairingJob = null
        isPairingRunning.set(false)
        AppNotifications.cancelAutoPairingNotification(this)
    }

    override fun onInterrupt() {
        // No-op
    }

    private fun markDisconnectedOnce() {
        isConnected = false
        if (instanceRef?.get() === this) {
            instanceRef = null
        }
        cancelPairingInternal()
        promptHandler.clearPending()
        mainHandler.removeCallbacksAndMessages(null)
        if (disconnectedNotified.compareAndSet(false, true)) {
            DebuggingGuardManager.onAccessibilityServiceDisconnected(applicationContext)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        markDisconnectedOnce()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        markDisconnectedOnce()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WirelessAdbA11y"
        private const val PROMPT_CONTENT_WINDOW_MS = 3_000L

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        private var instanceRef: WeakReference<WirelessAdbAccessibilityService>? = null

        fun cancelActiveAutoPairing() {
            instanceRef?.get()?.cancelPairingInternal()
        }

        fun refreshConfiguration() {
            instanceRef?.get()?.let { svc ->
                svc.mainHandler.post { svc.refreshServiceConfiguration() }
            }
        }
    }
}
