package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class WirelessAdbAccessibilityService : AccessibilityService() {

    private data class LocalizedLabels(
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var lastPromptHandledAtMs: Long = 0L
    private var lastPromptWindowStateAtMs: Long = 0L
    private var lastNavStepAtMs: Long = 0L
    private var autoScrollCount: Int = 0
    private var scrollForward: Boolean = true
    private var lastScrollSignature: Int = 0
    private var wirelessRowClickAttempts: Int = 0
    private var masterSwitchClickAttempts: Int = 0
    private var pairCodeClickAttempts: Int = 0
    private var lastSessionDeadlineMs: Long = 0L

    private val isPairingRunning = AtomicBoolean(false)
    private val disconnectedNotified = AtomicBoolean(false)
    private var activePairingJob: Job? = null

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
        val snapshot = collectRelevantWindowNodes()
        try {
            for (windowNodes in snapshot.windowNodeLists) {
                if (isWirelessDebuggingNetworkPrompt(windowNodes)) {
                    handleNetworkAllowPrompt(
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

        val snapshot = collectRelevantWindowNodes()
        try {
            // First scan all interactive windows for the SystemUI/Settings network allow prompt
            for (windowNodes in snapshot.windowNodeLists) {
                if (isWirelessDebuggingNetworkPrompt(windowNodes)) {
                    handleNetworkAllowPrompt(windowNodes, allowDuringActivePairing = true)
                    return@Runnable
                }
            }

            if (snapshot.activeSettingsNodes != null) {
                handleAutoPairingFlow(snapshot.activeSettingsNodes)
            }
        } finally {
            snapshot.recycleCompat()
        }
    }

    private val labelsLock = Any()
    private var pendingAllowTapRunnable: Runnable? = null

    @Volatile
    private var labels: LocalizedLabels? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        disconnectedNotified.set(false)
        instanceRef = WeakReference(this)
        isConnected = true
        DebuggingGuardManager.onAccessibilityServiceConnected(this)
        refreshServiceConfiguration()
        serviceScope.launch { reloadExternalLabels() }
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
        serviceScope.launch { reloadExternalLabels() }
    }

    private fun refreshServiceConfiguration() {
        val info = runCatching { serviceInfo }.getOrNull() ?: return
        val autoPairing = AppPrefs.isAutoPairingActive(this)
        val autoAllow = AppPrefs.isAutoAllowDialogEnabled(this)
        val autoAllowHasRules = autoAllow &&
            (AppPrefs.isAllowAnyWifi(this) || AppPrefs.getTrustedWifiEntries(this).isNotEmpty())
        val guardActive = DebuggingGuardManager.isDisableUsbDebugForSelectedAppsEnabled(this) &&
            DebuggingGuardManager.getUsbDebugGuardPackages(this).isNotEmpty()

        when {
            autoPairing -> {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                info.packageNames = if (guardActive) null else arrayOf(PKG_SYSTEMUI, PKG_SETTINGS)
                info.flags = AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                info.notificationTimeout = 100L
            }
            guardActive -> {
                // Only listen to window state transitions across all apps (zero scroll/typing IPC spam)
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                info.packageNames = null
                info.flags = AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    (if (autoAllowHasRules) AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS else 0)
                info.notificationTimeout = 150L
            }
            autoAllowHasRules -> {
                // Restrict strictly to SystemUI & Settings when App Guard is off
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                info.packageNames = arrayOf(PKG_SYSTEMUI, PKG_SETTINGS)
                info.flags = AccessibilityServiceInfo.DEFAULT or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                info.notificationTimeout = 120L
            }
            else -> {
                // Zero-event idle keep-alive (e.g., Screen-off USB debugging re-enable only):
                // keeps process unfrozen for instant ACTION_SCREEN_OFF delivery with zero Accessibility IPC.
                info.eventTypes = 0
                info.packageNames = arrayOf(packageName)
                info.flags = AccessibilityServiceInfo.DEFAULT
                info.notificationTimeout = 500L
            }
        }
        runCatching { serviceInfo = info }
            .onFailure { Log.w(TAG, "Failed updating AccessibilityServiceInfo: ${it.message}") }
    }

    private fun getLabels(): LocalizedLabels {
        return labels ?: synchronized(labelsLock) {
            labels ?: reloadExternalLabels()
        }
    }

    private fun reloadExternalLabels(): LocalizedLabels = synchronized(labelsLock) {
        val loaded = LocalizedLabels(
            wirelessPromptTitles = mergeWithFallbacks(
                loadExternalStrings(PKG_SYSTEMUI, "wifi_debugging_title"),
                listOf("allow wireless debugging on this network")
            ),
            alwaysAllowLabels = mergeWithFallbacks(
                loadExternalStrings(PKG_SYSTEMUI, "wifi_debugging_always"),
                listOf("always allow on this network", "always allow")
            ),
            allowButtonLabels = mergeWithFallbacks(
                loadExternalStrings(PKG_SYSTEMUI, "wifi_debugging_allow"),
                listOf("allow")
            ),
            usbPromptTitles = mergeWithFallbacks(
                loadExternalStrings(PKG_SYSTEMUI, "usb_debugging_title"),
                listOf("allow usb debugging", "usb debugging", "rsa key fingerprint")
            ),
            wirelessRowTitles = mergeWithFallbacks(
                loadExternalStrings(
                    PKG_SETTINGS,
                    "enable_adb_wireless",
                    "adb_wireless_settings",
                    "adb_wireless_title",
                    "adb_wireless"
                ),
                listOf("wireless debugging")
            ),
            pairWithCodeTitles = mergeWithFallbacks(
                loadExternalStrings(PKG_SETTINGS, "adb_pair_method_code_title"),
                listOf("pair device with pairing code", "pair with pairing code")
            ),
            wirelessSubpageClues = mergeWithFallbacks(
                loadExternalStrings(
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
                loadExternalStrings(PKG_SETTINGS, "adb_wireless_no_network_msg"),
                listOf("connect to a wi-fi network", "not connected to wi-fi")
            ),
            pairingDialogClues = mergeWithFallbacks(
                loadExternalStrings(
                    PKG_SETTINGS,
                    "adb_pairing_device_dialog_title",
                    "adb_pairing_device_dialog_pairing_code_label"
                ),
                listOf("pairing code", "pair with device")
            )
        )
        labels = loaded
        Log.i(
            TAG,
            "Loaded localized labels: wirelessRow=${loaded.wirelessRowTitles}, " +
                "pairCode=${loaded.pairWithCodeTitles}, allow=${loaded.allowButtonLabels}"
        )
        loaded
    }

    @SuppressLint("DiscouragedApi")
    private fun loadExternalStrings(
        pkgName: String,
        vararg resNames: String
    ): List<String> {
        val res = runCatching { packageManager.getResourcesForApplication(pkgName) }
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

    private fun scheduleAutoPairingCheck(delayMs: Long) {
        mainHandler.removeCallbacks(pendingNavScanRunnable)
        mainHandler.postDelayed(pendingNavScanRunnable, delayMs)
    }

    private fun scheduleSessionTimeoutCleanup(deadlineMs: Long) {
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        mainHandler.postDelayed(sessionTimeoutRunnable, remaining + 300L)
    }

    private class RelevantWindowSnapshot(
        val windowNodeLists: List<List<AccessibilityNodeInfo>>,
        val activeSettingsNodes: List<AccessibilityNodeInfo>?
    ) {
        fun recycleCompat() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            for (list in windowNodeLists) {
                for (node in list) {
                    @Suppress("DEPRECATION")
                    runCatching { node.recycle() }
                }
            }
        }
    }

    private fun recycleNodeCompat(node: AccessibilityNodeInfo?) {
        if (node == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
    }

    private fun collectRelevantWindowNodes(): RelevantWindowSnapshot {
        val windowsNodes = ArrayList<List<AccessibilityNodeInfo>>()
        var activeSettingsNodes: List<AccessibilityNodeInfo>? = null

        val activeRoot = rootInActiveWindow
        var activeRootCollected = false
        if (activeRoot != null) {
            val activePkg = activeRoot.packageName?.toString()
            if (activePkg == PKG_SYSTEMUI || activePkg == PKG_SETTINGS) {
                val collected = collectNodes(activeRoot)
                windowsNodes.add(collected)
                activeRootCollected = true
                if (activePkg == PKG_SETTINGS) {
                    activeSettingsNodes = collected
                }
            }
        }

        val liveWindows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())
        try {
            for (win in liveWindows) {
                val winType = win.type
                if (winType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    winType == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER ||
                    winType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                ) {
                    continue
                }
                val winRoot = runCatching { win.root }.getOrNull() ?: continue
                if (activeRoot != null && winRoot == activeRoot) {
                    if (winRoot !== activeRoot) recycleNodeCompat(winRoot)
                    continue
                }
                val winPkg = winRoot.packageName?.toString()
                if (winPkg == PKG_SYSTEMUI || winPkg == PKG_SETTINGS) {
                    windowsNodes.add(collectNodes(winRoot))
                } else {
                    recycleNodeCompat(winRoot)
                }
            }
        } finally {
            if (!activeRootCollected) {
                recycleNodeCompat(activeRoot)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                for (win in liveWindows) {
                    @Suppress("DEPRECATION")
                    runCatching { win.recycle() }
                }
            }
        }
        return RelevantWindowSnapshot(windowsNodes, activeSettingsNodes)
    }

    private fun isIgnoredSystemUiChromeEvent(event: AccessibilityEvent): Boolean {
        val cls = event.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
        if (cls.isEmpty()) return false
        return cls.contains("notificationshade") ||
            cls.contains("statusbar") ||
            cls.contains("navigationbar") ||
            cls.contains("volumedialog") ||
            cls.contains("keyguard") ||
            cls.contains("bouncer") ||
            cls.contains("toast") ||
            cls.contains("qsfooter") ||
            cls.contains("qspanel")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.let { DebuggingGuardManager.onAccessibilityEvent(applicationContext, it) }
        if (event == null) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg != PKG_SYSTEMUI && pkg != PKG_SETTINGS) return

        val autoPairingActive = AppPrefs.isAutoPairingActive(this)
        val autoAllowEnabled = AppPrefs.isAutoAllowDialogEnabled(this)
        if (!autoPairingActive && !autoAllowEnabled) return

        if (!autoPairingActive) {
            if (pkg == PKG_SYSTEMUI && isIgnoredSystemUiChromeEvent(event)) {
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

        val snapshot = collectRelevantWindowNodes()
        try {
            // 1. Inspect relevant windows for the Wireless Debugging network prompt first
            for (windowNodes in snapshot.windowNodeLists) {
                if (isWirelessDebuggingNetworkPrompt(windowNodes)) {
                    handleNetworkAllowPrompt(windowNodes, allowDuringActivePairing = autoPairingActive)
                    return
                }
            }

            // If content-change events are muted for battery saving during App Guard,
            // do one lightweight delayed re-check only for SystemUI or dialog-like Settings windows
            // (avoid double Binder tree dumps when browsing regular Settings screens).
            if (!autoPairingActive && autoAllowEnabled &&
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                val clsLower = event.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
                val mayBePromptDialog = pkg == PKG_SYSTEMUI ||
                    clsLower.isEmpty() ||
                    clsLower.contains("dialog") ||
                    clsLower.contains("alert")
                if (mayBePromptDialog) {
                    mainHandler.removeCallbacks(pendingPromptRetryRunnable)
                    mainHandler.postDelayed(pendingPromptRetryRunnable, 350L)
                }
            }

            // 2. If user started Auto-Pair via Accessibility, reuse collected Settings nodes
            if (autoPairingActive && snapshot.activeSettingsNodes != null) {
                handleAutoPairingFlow(snapshot.activeSettingsNodes)
            }
        } finally {
            snapshot.recycleCompat()
        }
    }

    private fun handleNetworkAllowPrompt(
        allNodes: List<AccessibilityNodeInfo>,
        allowDuringActivePairing: Boolean
    ) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastPromptHandledAtMs < PROMPT_COOLDOWN_MS) return

        val matchedNetwork = findTrustedNetworkMatch(allNodes)
            ?: if (allowDuringActivePairing) "current Wi-Fi (auto-pair)" else null

        if (matchedNetwork == null) {
            val msg = "Skipped prompt: Wi-Fi not in trusted list"
            Log.i(TAG, msg)
            AppPrefs.setLastAccessibilityAction(this, msg)
            lastPromptHandledAtMs = now
            return
        }

        val checkboxNode = findAlwaysAllowCheckbox(allNodes)
        val allowButton = findAllowButton(allNodes) ?: return

        lastPromptHandledAtMs = now

        if (allowDuringActivePairing) {
            AppNotifications.showAutoPairingNotification(
                this,
                "Allowing Wireless debugging on this Wi-Fi network..."
            )
        }

        if (checkboxNode != null && !checkboxNode.isCheckedCompat()) {
            val checkedClick = clickNodeOrParent(checkboxNode) || tapNodeCenterGesture(checkboxNode)
            Log.i(TAG, "Clicked 'Always allow on this network' checkbox: $checkedClick")
            pendingAllowTapRunnable?.let { mainHandler.removeCallbacks(it) }
            val tapRunnable = Runnable {
                pendingAllowTapRunnable = null
                if (!isConnected) return@Runnable
                val snapshot = collectRelevantWindowNodes()
                try {
                    val freshNodes = snapshot.windowNodeLists
                        .firstOrNull { isWirelessDebuggingNetworkPrompt(it) }
                        ?: return@Runnable
                    val freshAllow = findAllowButton(freshNodes) ?: return@Runnable
                    val allowed = clickNodeOrParent(freshAllow) || tapNodeCenterGesture(freshAllow)
                    val msg = if (allowed) {
                        "Allowed on $matchedNetwork (checked Always allow)"
                    } else {
                        "Checkbox clicked on $matchedNetwork, but Allow tap failed"
                    }
                    Log.i(TAG, msg)
                    AppPrefs.setLastAccessibilityAction(this, msg)
                    if (allowDuringActivePairing) {
                        scheduleAutoPairingCheck(700L)
                    }
                } finally {
                    snapshot.recycleCompat()
                }
            }
            pendingAllowTapRunnable = tapRunnable
            mainHandler.postDelayed(tapRunnable, 200L)
        } else {
            val allowed = clickNodeOrParent(allowButton) || tapNodeCenterGesture(allowButton)
            val msg = if (allowed) {
                "Allowed on $matchedNetwork"
            } else {
                "Failed tapping Allow on $matchedNetwork"
            }
            Log.i(TAG, msg)
            AppPrefs.setLastAccessibilityAction(this, msg)
            if (allowDuringActivePairing) {
                scheduleAutoPairingCheck(700L)
            }
        }
    }

    private fun handleAutoPairingFlow(nodes: List<AccessibilityNodeInfo>) {
        if (isPairingRunning.get()) return

        val currentLabels = getLabels()

        // Reset state when a new auto-pairing session begins
        val currentDeadline = AppPrefs.getAutoPairingDeadlineMs(this)
        if (currentDeadline != lastSessionDeadlineMs) {
            lastSessionDeadlineMs = currentDeadline
            autoScrollCount = 0
            scrollForward = true
            lastScrollSignature = 0
            wirelessRowClickAttempts = 0
            masterSwitchClickAttempts = 0
            pairCodeClickAttempts = 0
            if (currentDeadline > 0L) {
                scheduleSessionTimeoutCleanup(currentDeadline)
            }
        }

        // Step A: Are we looking at the "Pair with device" code + IP:port dialog?
        val parsedPairing = extractPairingInfo(nodes, currentLabels)
        if (parsedPairing != null) {
            mainHandler.removeCallbacks(pendingNavScanRunnable)
            startBackgroundPairing(parsedPairing.host, parsedPairing.port, parsedPairing.code)
            return
        }

        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastNavStepAtMs
        if (elapsed < NAV_STEP_COOLDOWN_MS) {
            scheduleAutoPairingCheck((NAV_STEP_COOLDOWN_MS - elapsed) + 60L)
            return
        }

        // Step B: Are we on the "Wireless debugging" subpage?
        val pairWithCodeNode = findNodeByTextContains(nodes, currentLabels.pairWithCodeTitles)
        val isOnWirelessSubpage = pairWithCodeNode != null ||
            hasToolbarTitle(nodes, currentLabels.wirelessRowTitles) ||
            findNodeByTextContains(nodes, currentLabels.wirelessSubpageClues) != null

        if (isOnWirelessSubpage) {
            wirelessRowClickAttempts = 0

            // B1. If "Pair device with pairing code" is visible and enabled, tap it
            if (pairWithCodeNode != null && isNodeOrParentEnabled(pairWithCodeNode)) {
                lastNavStepAtMs = now
                masterSwitchClickAttempts = 0
                pairCodeClickAttempts++
                AppNotifications.showAutoPairingNotification(
                    this,
                    "Opening pairing code dialog..."
                )
                val clicked = tapRowWithGestureFallback(
                    node = pairWithCodeNode,
                    preferGesture = pairCodeClickAttempts >= 2
                )
                Log.i(TAG, "Tapped 'Pair device with pairing code' (attempt $pairCodeClickAttempts): $clicked")
                scheduleAutoPairingCheck(750L)
                return
            }

            // B2. Check if Wireless debugging master toggle is OFF and turn it ON
            val masterSwitch = findMasterSwitchCandidate(nodes)
            if (masterSwitch != null && !masterSwitch.isCheckedCompat()) {
                // If switch is disabled or "connect to Wi-Fi" message is shown, notify user clearly
                val noWifiWarning = findNodeByTextContains(nodes, currentLabels.noWifiClues) != null
                if (!masterSwitch.isEnabled || noWifiWarning) {
                    val msg = "Connect to Wi-Fi first to enable Wireless debugging."
                    AppNotifications.showAutoPairingNotification(this, msg)
                    AppPrefs.setLastAccessibilityAction(this, msg)
                    lastNavStepAtMs = now
                    scheduleAutoPairingCheck(1_500L)
                    return
                }

                lastNavStepAtMs = now
                masterSwitchClickAttempts++
                AppNotifications.showAutoPairingNotification(
                    this,
                    "Enabling Wireless debugging toggle (attempt $masterSwitchClickAttempts)..."
                )

                val toggled = toggleMasterSwitch(masterSwitch, nodes, masterSwitchClickAttempts)
                Log.i(TAG, "Attempted enabling Wireless debugging switch (attempt $masterSwitchClickAttempts): $toggled")
                AppPrefs.setLastAccessibilityAction(
                    this,
                    "Enabling Wireless debugging toggle (attempt $masterSwitchClickAttempts)"
                )
                scheduleAutoPairingCheck(900L)
                return
            }

            // B3. Fallback: if we have WRITE_SECURE_SETTINGS (re-pair case) and wireless ADB is still off
            val adbWifiEnabled = runCatching {
                Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
            }.getOrDefault(false)
            if (!adbWifiEnabled && AdbConnectionManager.hasWriteSecureSettings(this)) {
                lastNavStepAtMs = now
                runCatching {
                    Settings.Global.putInt(contentResolver, "adb_wifi_enabled", 1)
                }
                AppNotifications.showAutoPairingNotification(
                    this,
                    "Enabled Wireless debugging via secure settings; waiting for pairing option..."
                )
                scheduleAutoPairingCheck(1_000L)
                return
            }

            // B4. Switch is ON (or not yet detected) -> scroll slightly if needed to reveal pairing row
            if (autoScrollCount < MAX_AUTO_SCROLLS) {
                val scrollable = findBestScrollableContainer(nodes)
                if (scrollable != null) {
                    lastNavStepAtMs = now
                    autoScrollCount++
                    scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    scheduleAutoPairingCheck(650L)
                } else {
                    scheduleAutoPairingCheck(800L)
                }
            }
            return
        }

        // Step C: On Developer Options -> find and open "Wireless debugging" (avoiding its right-side Switch)
        val wirelessDebugNode = findWirelessDebuggingRowNode(nodes, currentLabels.wirelessRowTitles)
        if (wirelessDebugNode != null) {
            lastNavStepAtMs = now
            wirelessRowClickAttempts++
            val useGesture = wirelessRowClickAttempts >= 2
            AppNotifications.showAutoPairingNotification(
                this,
                "Opening Wireless debugging settings..."
            )
            val clicked = tapRowWithGestureFallback(
                node = wirelessDebugNode,
                preferGesture = useGesture
            )
            val method = if (useGesture) "gesture" else "accessibility click"
            Log.i(TAG, "Tapped 'Wireless debugging' row via $method (attempt $wirelessRowClickAttempts): $clicked")
            AppPrefs.setLastAccessibilityAction(
                this,
                "Tapped Wireless debugging ($method, attempt $wirelessRowClickAttempts)"
            )
            scheduleAutoPairingCheck(750L)
            return
        }

        // Step D: Scroll Developer Options to locate "Wireless debugging" (reversing if bottom is reached)
        if (autoScrollCount < MAX_AUTO_SCROLLS) {
            val scrollable = findBestScrollableContainer(nodes)
            if (scrollable != null) {
                val currentSig = computeVisibleTextSignature(nodes)
                if (autoScrollCount > 0 && currentSig == lastScrollSignature) {
                    scrollForward = !scrollForward
                }
                lastScrollSignature = currentSig

                val action = if (scrollForward) {
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                } else {
                    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }

                lastNavStepAtMs = now
                autoScrollCount++
                AppNotifications.showAutoPairingNotification(
                    this,
                    "Searching Developer Options for Wireless debugging (step $autoScrollCount)..."
                )
                var scrolled = scrollable.performAction(action)
                if (!scrolled) {
                    scrollForward = !scrollForward
                    val fallbackAction = if (scrollForward) {
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    } else {
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    }
                    scrolled = scrollable.performAction(fallbackAction)
                }
                Log.i(TAG, "Scrolled Developer Options (forward=$scrollForward, step=$autoScrollCount): $scrolled")
                scheduleAutoPairingCheck(550L)
            } else {
                scheduleAutoPairingCheck(700L)
            }
        } else {
            AppPrefs.stopAutoPairingSession(this)
            AppNotifications.cancelAutoPairingNotification(this)
            val msg = "Auto-pairing stopped: could not find 'Wireless debugging' in Developer Options."
            AppPrefs.setLastAccessibilityAction(this, msg)
            AppNotifications.postStatusNotification(this, "Auto-pairing stopped", msg)
        }
    }

    private fun toggleMasterSwitch(
        switchNode: AccessibilityNodeInfo,
        allNodes: List<AccessibilityNodeInfo>,
        attempt: Int
    ): Boolean {
        val switchBar = findMainSwitchBarContainer(switchNode, allNodes)

        // Attempt 1: Prefer clicking the AOSP MainSwitchBar container (or switch itself),
        // falling back to gesture tap if ACTION_CLICK returns false.
        if (attempt == 1) {
            if (switchBar != null &&
                switchBar.isClickable &&
                switchBar.isEnabled &&
                switchBar.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return true
            }
            if (clickNodeOrParent(switchNode)) {
                return true
            }
            return tapNodeCenterGesture(switchNode)
        }

        // Attempt 2: Direct gesture tap on the Switch widget's screen center (handles Compose / M3 Expressive)
        if (attempt == 2) {
            if (tapNodeCenterGesture(switchNode)) return true
            if (switchBar != null && tapNodeCenterGesture(switchBar)) return true
            return clickNodeOrParent(switchNode)
        }

        // Attempt 3+: Alternate between gesture-tapping the switch bar and the switch widget
        return if (attempt % 2 == 1 && switchBar != null) {
            tapNodeCenterGesture(switchBar) || tapNodeCenterGesture(switchNode)
        } else {
            tapNodeCenterGesture(switchNode) || clickNodeOrParent(switchNode)
        }
    }

    private fun findMainSwitchBarContainer(
        switchNode: AccessibilityNodeInfo,
        allNodes: List<AccessibilityNodeInfo>
    ): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = switchNode
        var depth = 0
        try {
            while (current != null && depth < 5) {
                val id = current.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                if (id.contains("main_switch_bar") || id.contains("switch_bar")) {
                    val ownedMatch = if (current === switchNode) {
                        switchNode
                    } else {
                        allNodes.firstOrNull { it == current }
                    }
                    if (ownedMatch != null) return ownedMatch
                    break
                }
                val next = current.parent
                if (current !== switchNode) recycleNodeCompat(current)
                current = next
                depth++
            }
        } finally {
            if (current != null && current !== switchNode) {
                recycleNodeCompat(current)
            }
        }
        return allNodes.firstOrNull { node ->
            val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            node.isVisibleToUser && (id.contains("main_switch_bar") || id.contains("switch_bar"))
        }
    }

    private fun findMasterSwitchCandidate(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        fun isSwitchLike(node: AccessibilityNodeInfo): Boolean {
            if (!node.isVisibleToUser || isInsideToolbarOrHeader(node)) return false
            val cls = node.className?.toString().orEmpty()
            val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            return node.isCheckable ||
                cls.endsWith("Switch") ||
                cls.endsWith("SwitchCompat") ||
                cls.endsWith("MaterialSwitch") ||
                cls.endsWith("ToggleButton") ||
                cls.endsWith("CompoundButton") ||
                id.contains("switch_widget") ||
                id.contains("switchwidget")
        }

        val candidates = nodes.filter { isSwitchLike(it) }
        if (candidates.isEmpty()) {
            // Fallback: look for MainSwitchBar container itself if OEM didn't expose inner Switch
            return nodes.firstOrNull { node ->
                val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                node.isVisibleToUser &&
                    (id.contains("main_switch_bar") || id.contains("switch_bar"))
            }
        }

        // Prefer an explicit Switch widget (not a wrapper) near the top of the screen
        val explicitSwitches = candidates.filter { node ->
            val cls = node.className?.toString().orEmpty()
            cls.endsWith("Switch") || cls.endsWith("SwitchCompat") || cls.endsWith("MaterialSwitch")
        }
        val pool = if (explicitSwitches.isNotEmpty()) explicitSwitches else candidates
        return pool.minByOrNull { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            r.top
        }
    }

    private data class PairingInfo(val host: String, val port: Int, val code: String)

    private fun extractPairingInfo(
        nodes: List<AccessibilityNodeInfo>,
        currentLabels: LocalizedLabels
    ): PairingInfo? {
        val allText = nodes
            .mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }

        if (allText.isEmpty()) return null
        val joinedLower = allText.joinToString("\n").lowercase(Locale.getDefault())

        val looksLikePairingDialog = currentLabels.pairingDialogClues.any { joinedLower.contains(it) } ||
            nodes.any {
                val id = it.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                id.contains("pairing_code")
            }
        if (!looksLikePairingDialog) return null

        // 1. Extract 6-digit pairing code (prefer explicit pairing_code view ID)
        var code: String? = nodes.firstOrNull {
            it.viewIdResourceName?.lowercase(Locale.ROOT)?.contains("pairing_code") == true
        }?.text?.toString()?.filter { it.isDigit() }?.takeIf { it.length == 6 }

        if (code == null) {
            for (line in allText) {
                val digitsOnly = line.replace(" ", "").replace("-", "")
                if (digitsOnly.length == 6 && digitsOnly.all { it.isDigit() }) {
                    code = digitsOnly
                    break
                }
            }
        }
        if (code == null) {
            val match = SIX_DIGIT_REGEX.find(allText.joinToString(" "))
            code = match?.groupValues?.getOrNull(1)
        }
        if (code == null) return null

        // 2. Extract IP & port (prefer explicit ip_addr view ID)
        val idIpText = nodes.firstOrNull {
            it.viewIdResourceName?.lowercase(Locale.ROOT)?.contains("ip_addr") == true
        }?.text?.toString().orEmpty()

        val ipMatch = IP_PORT_REGEX.find(idIpText)
            ?: allText.firstNotNullOfOrNull { IP_PORT_REGEX.find(it) }
            ?: return null

        val host = ipMatch.groupValues[1]
        val port = ipMatch.groupValues[2].toIntOrNull() ?: return null
        if (port !in 1..65535) return null

        return PairingInfo(host = host, port = port, code = code)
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

                    // Return user to Auto TCP/IP UI if allowed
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
        pendingAllowTapRunnable = null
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

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            result.add(node)
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }
        return result
    }

    private fun computeVisibleTextSignature(nodes: List<AccessibilityNodeInfo>): Int {
        return nodes
            .asSequence()
            .filter { it.isVisibleToUser }
            .mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .take(25)
            .joinToString("|")
            .hashCode()
    }

    private fun isInsideToolbarOrHeader(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        return try {
            while (current != null && depth < 4) {
                val id = current.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                val cls = current.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
                val matched = id.contains("action_bar") ||
                    id.contains("toolbar") ||
                    id.contains("collapsing_toolbar") ||
                    id.contains("app_bar") ||
                    cls.contains("toolbar")
                if (matched) {
                    return true
                }
                val next = current.parent
                if (current !== node) recycleNodeCompat(current)
                current = next
                depth++
            }
            false
        } finally {
            if (current != null && current !== node) {
                recycleNodeCompat(current)
            }
        }
    }

    private fun hasToolbarTitle(
        nodes: List<AccessibilityNodeInfo>,
        targetsLower: List<String>
    ): Boolean {
        return nodes.any { node ->
            if (!node.isVisibleToUser || !isInsideToolbarOrHeader(node)) return@any false
            val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "")
                .trim()
                .lowercase(Locale.getDefault())
            text.isNotEmpty() && targetsLower.any { it == text }
        }
    }

    private fun findWirelessDebuggingRowNode(
        nodes: List<AccessibilityNodeInfo>,
        targetsLower: List<String>
    ): AccessibilityNodeInfo? {
        fun nodeLabel(node: AccessibilityNodeInfo): String {
            return (node.text?.toString() ?: node.contentDescription?.toString() ?: "")
                .trim()
                .lowercase(Locale.getDefault())
        }

        fun isValidCandidate(node: AccessibilityNodeInfo): Boolean {
            if (!node.isVisibleToUser) return false
            if (isInsideToolbarOrHeader(node)) return false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            return rect.width() > 0 && rect.height() > 0
        }

        val exactMatches = nodes.filter { node ->
            val label = nodeLabel(node)
            label.isNotEmpty() && targetsLower.any { it == label } && isValidCandidate(node)
        }
        exactMatches.firstOrNull { it.viewIdResourceName == "android:id/title" }?.let { return it }
        exactMatches.firstOrNull()?.let { return it }

        return nodes.firstOrNull { node ->
            val label = nodeLabel(node)
            label.isNotEmpty() &&
                label.length <= 40 &&
                !label.startsWith("use ") &&
                targetsLower.any { label.contains(it) } &&
                isValidCandidate(node)
        }
    }

    private fun findNodeByTextContains(
        nodes: List<AccessibilityNodeInfo>,
        phrasesLower: List<String>
    ): AccessibilityNodeInfo? {
        return nodes.firstOrNull { node ->
            if (!node.isVisibleToUser) return@firstOrNull false
            val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "")
                .trim()
                .lowercase(Locale.getDefault())
            text.isNotEmpty() && phrasesLower.any { phrase -> text.contains(phrase) }
        }
    }

    private fun findBestScrollableContainer(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val candidates = nodes.filter { node ->
            node.isScrollable &&
                node.isVisibleToUser &&
                node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                        it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
        }
        if (candidates.isEmpty()) return null

        fun nodeHeight(node: AccessibilityNodeInfo): Int {
            val r = Rect()
            node.getBoundsInScreen(r)
            return r.height()
        }

        val listCandidates = candidates.filter { node ->
            val cls = node.className?.toString().orEmpty()
            cls.endsWith("RecyclerView") || cls.endsWith("ListView") || cls.endsWith("ScrollView")
        }
        return (if (listCandidates.isNotEmpty()) listCandidates else candidates)
            .maxByOrNull { nodeHeight(it) }
    }

    private fun isNodeOrParentEnabled(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        return try {
            while (current != null && depth < 4) {
                if (!current.isEnabled) {
                    return false
                }
                val next = current.parent
                if (current !== node) recycleNodeCompat(current)
                current = next
                depth++
            }
            true
        } finally {
            if (current != null && current !== node) {
                recycleNodeCompat(current)
            }
        }
    }

    private fun containsToggleDescendant(root: AccessibilityNodeInfo): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        val tempNodes = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        return try {
            while (stack.isNotEmpty() && visited < 24) {
                val n = stack.removeLast()
                visited++
                val cls = n.className?.toString().orEmpty()
                if (n.isCheckable ||
                    cls.endsWith("Switch") ||
                    cls.endsWith("SwitchCompat") ||
                    cls.endsWith("MaterialSwitch") ||
                    cls.endsWith("CheckBox")
                ) {
                    return true
                }
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { child ->
                        tempNodes.add(child)
                        stack.add(child)
                    }
                }
            }
            false
        } finally {
            for (temp in tempNodes) {
                recycleNodeCompat(temp)
            }
        }
    }

    private fun tapRowWithGestureFallback(
        node: AccessibilityNodeInfo,
        preferGesture: Boolean
    ): Boolean {
        if (preferGesture && tapNodeCenterGesture(node)) {
            return true
        }
        if (clickRowAvoidingSwitch(node)) {
            return true
        }
        return tapNodeCenterGesture(node)
    }

    private fun clickRowAvoidingSwitch(node: AccessibilityNodeInfo): Boolean {
        var fallbackRowCandidate: AccessibilityNodeInfo? = null
        val tempAncestors = ArrayList<AccessibilityNodeInfo>()
        var current: AccessibilityNodeInfo? = node
        var depth = 0

        return try {
            while (current != null && depth < 6) {
                val cls = current.className?.toString().orEmpty()
                val isToggleWidget = current.isCheckable ||
                    cls.endsWith("Switch") ||
                    cls.endsWith("SwitchCompat") ||
                    cls.endsWith("MaterialSwitch") ||
                    cls.endsWith("CheckBox") ||
                    cls.endsWith("CompoundButton")

                if (!isToggleWidget && current.isClickable && current.isEnabled) {
                    if (!containsToggleDescendant(current)) {
                        if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            return true
                        }
                    } else if (fallbackRowCandidate == null) {
                        fallbackRowCandidate = current
                    }
                }
                val parent = current.parent
                if (parent != null) tempAncestors.add(parent)
                current = parent
                depth++
            }

            if (fallbackRowCandidate != null &&
                fallbackRowCandidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ) {
                return true
            }

            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } finally {
            for (temp in tempAncestors) {
                recycleNodeCompat(temp)
            }
        }
    }

    private fun tapNodeCenterGesture(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() <= 0 || rect.height() <= 0) return false

        val x = rect.centerX().toFloat()
        val y = rect.centerY().toFloat()
        if (x < 0f || y < 0f) return false

        return runCatching {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }.onFailure { err ->
            Log.w(TAG, "Gesture tap failed at ($x, $y): ${err.message}")
        }.getOrDefault(false)
    }

    private fun isWirelessDebuggingNetworkPrompt(nodes: List<AccessibilityNodeInfo>): Boolean {
        val currentLabels = getLabels()
        val combinedText = nodes
            .mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .lowercase(Locale.getDefault())

        val hasWirelessId = nodes.any { node ->
            val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            id.contains("adb_wireless") || id.contains("wireless_debug")
        }

        val matchesWirelessTitle = currentLabels.wirelessPromptTitles.any { combinedText.contains(it) }
        val matchesAlwaysAllow = currentLabels.alwaysAllowLabels.any { combinedText.contains(it) }
        val matchesWirelessRow = currentLabels.wirelessRowTitles.any { combinedText.contains(it) }

        val looksLikeUsbPrompt = currentLabels.usbPromptTitles.any { combinedText.contains(it) }
        if (looksLikeUsbPrompt && !hasWirelessId && !matchesWirelessTitle && !matchesWirelessRow) {
            return false
        }

        if (hasWirelessId || matchesWirelessTitle) {
            return findAllowButton(nodes) != null
        }

        val softMatch = (matchesAlwaysAllow && (matchesWirelessRow ||
            combinedText.contains("bssid") ||
            combinedText.contains("ssid") ||
            combinedText.contains("this network"))) ||
            (matchesWirelessRow &&
                (combinedText.contains("this network") ||
                    combinedText.contains("bssid") ||
                    combinedText.contains("ssid")))

        if (!softMatch) return false

        return findAllowButton(nodes) != null && findAlwaysAllowCheckbox(nodes) != null
    }

    private fun findTrustedNetworkMatch(nodes: List<AccessibilityNodeInfo>): String? {
        if (AppPrefs.isAllowAnyWifi(this)) {
            return "any Wi-Fi"
        }

        val trustedEntries = AppPrefs.getTrustedWifiEntries(this)
        if (trustedEntries.isEmpty()) return null

        val textLines = nodes
            .mapNotNull { it.text?.toString() }
            .flatMap { it.lineSequence().toList() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        for (entry in trustedEntries) {
            val normalizedEntry = entry.trim().trim('"')
            if (normalizedEntry.isEmpty()) continue

            val matched = textLines.any { line ->
                val cleanLine = line.trim('"')
                if (cleanLine.equals(normalizedEntry, ignoreCase = true)) {
                    return@any true
                }
                val afterColon = line.substringAfter(':', "").trim().trim('"')
                if (afterColon.equals(normalizedEntry, ignoreCase = true)) {
                    return@any true
                }
                line.contains("\"$normalizedEntry\"", ignoreCase = true)
            }
            if (matched) return normalizedEntry
        }

        return null
    }

    private fun findAlwaysAllowCheckbox(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val currentLabels = getLabels()
        return nodes.firstOrNull { node ->
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.lowercase(Locale.getDefault()).orEmpty()
            val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            (node.isCheckable || cls.endsWith("CheckBox") || cls.endsWith("CompoundButton")) &&
                (currentLabels.alwaysAllowLabels.any { text.contains(it) } ||
                    id.contains("always_allow") ||
                    id.contains("checkbox") ||
                    text.isNotEmpty())
        } ?: nodes.firstOrNull { node ->
            node.isCheckable || node.className?.toString().orEmpty().endsWith("CheckBox")
        }
    }

    private fun findAllowButton(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val currentLabels = getLabels()

        nodes.firstOrNull { node ->
            node.viewIdResourceName == "android:id/button1" && node.isEnabled
        }?.let { return it }

        return nodes.firstOrNull { node ->
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.trim()?.lowercase(Locale.getDefault()).orEmpty()
            node.isEnabled &&
                (cls.endsWith("Button") || node.isClickable) &&
                currentLabels.allowButtonLabels.any { it == text }
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        return try {
            while (current != null && depth < 4) {
                if (current.isClickable && current.isEnabled) {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                }
                val next = current.parent
                if (current !== node) recycleNodeCompat(current)
                current = next
                depth++
            }
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } finally {
            if (current != null && current !== node) {
                recycleNodeCompat(current)
            }
        }
    }

    companion object {
        private const val TAG = "WirelessAdbA11y"
        private const val PKG_SYSTEMUI = "com.android.systemui"
        private const val PKG_SETTINGS = "com.android.settings"
        private const val PROMPT_COOLDOWN_MS = 1_500L
        private const val PROMPT_CONTENT_WINDOW_MS = 3_000L
        private const val NAV_STEP_COOLDOWN_MS = 600L
        private const val MAX_AUTO_SCROLLS = 24
        private val FORMAT_SPEC_REGEX = Regex("""%\d*\$?[sd]""")
        private val SIX_DIGIT_REGEX = Regex("""\b(\d{6})\b""")
        private val IP_PORT_REGEX = Regex("""(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})""")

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
                svc.mainHandler.post {
                    if (isConnected) {
                        svc.refreshServiceConfiguration()
                    }
                }
            }
        }
    }
}

private fun android.view.accessibility.AccessibilityNodeInfo.isCheckedCompat(): Boolean {
    return if (android.os.Build.VERSION.SDK_INT >= 36) {
        getChecked() == android.view.accessibility.AccessibilityNodeInfo.CHECKED_STATE_TRUE
    } else {
        @Suppress("DEPRECATION")
        isChecked
    }
}
