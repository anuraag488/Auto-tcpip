package anu.autotcpip.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import anu.autotcpip.AdbConnectionManager
import anu.autotcpip.AppNotifications
import anu.autotcpip.AppPrefs
import java.util.Locale

internal data class PairingInfo(val host: String, val port: Int, val code: String)

internal class AutoPairingStateMachine(
    private val service: AccessibilityService,
    private val getLabels: () -> LocalizedA11yLabels,
    private val isPairingRunning: () -> Boolean,
    private val scheduleAutoPairingCheck: (Long) -> Unit,
    private val scheduleSessionTimeoutCleanup: (Long) -> Unit,
    private val onPairingDialogDetected: (PairingInfo) -> Unit
) {

    private var lastNavStepAtMs: Long = 0L
    private var autoScrollCount: Int = 0
    private var scrollForward: Boolean = true
    private var lastScrollSignature: Int = 0
    private var wirelessRowClickAttempts: Int = 0
    private var masterSwitchClickAttempts: Int = 0
    private var pairCodeClickAttempts: Int = 0
    private var lastSessionDeadlineMs: Long = 0L

    fun onSettingsScreenNodes(nodes: List<AccessibilityNodeInfo>) {
        if (isPairingRunning()) return

        val currentLabels = getLabels()

        // Reset counters when a new auto-pairing session begins
        val currentDeadline = AppPrefs.getAutoPairingDeadlineMs(service)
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

        // Step A: "Pair with device" code + IP:port dialog
        val parsedPairing = extractPairingInfo(nodes, currentLabels)
        if (parsedPairing != null) {
            onPairingDialogDetected(parsedPairing)
            return
        }

        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastNavStepAtMs
        if (elapsed < NAV_STEP_COOLDOWN_MS) {
            scheduleAutoPairingCheck((NAV_STEP_COOLDOWN_MS - elapsed) + 60L)
            return
        }

        // Step B: "Wireless debugging" subpage
        val pairWithCodeNode = A11yNodeHelpers.findNodeByTextContains(nodes, currentLabels.pairWithCodeTitles)
        val isOnWirelessSubpage = pairWithCodeNode != null ||
            A11yNodeHelpers.hasToolbarTitle(nodes, currentLabels.wirelessRowTitles) ||
            A11yNodeHelpers.findNodeByTextContains(nodes, currentLabels.wirelessSubpageClues) != null

        if (isOnWirelessSubpage) {
            handleWirelessSubpage(nodes, currentLabels, pairWithCodeNode, now)
            return
        }

        // Step C: Developer Options row for "Wireless debugging"
        val wirelessDebugNode = A11yNodeHelpers.findWirelessDebuggingRowNode(nodes, currentLabels.wirelessRowTitles)
        if (wirelessDebugNode != null) {
            handleDeveloperOptionsRow(wirelessDebugNode, now)
            return
        }

        // Step D: Scroll Developer Options to find "Wireless debugging"
        handleDeveloperOptionsScroll(nodes, now)
    }

    private fun handleWirelessSubpage(
        nodes: List<AccessibilityNodeInfo>,
        currentLabels: LocalizedA11yLabels,
        pairWithCodeNode: AccessibilityNodeInfo?,
        now: Long
    ) {
        wirelessRowClickAttempts = 0

        if (pairWithCodeNode != null && A11yNodeHelpers.isNodeOrParentEnabled(pairWithCodeNode)) {
            lastNavStepAtMs = now
            masterSwitchClickAttempts = 0
            pairCodeClickAttempts++
            AppNotifications.showAutoPairingNotification(
                service,
                "Opening pairing code dialog..."
            )
            val clicked = A11yNodeHelpers.tapRowWithGestureFallback(
                service = service,
                node = pairWithCodeNode,
                preferGesture = pairCodeClickAttempts >= 2
            )
            Log.i(TAG, "Tapped 'Pair device with pairing code' (attempt $pairCodeClickAttempts): $clicked")
            scheduleAutoPairingCheck(750L)
            return
        }

        val masterSwitch = A11yNodeHelpers.findMasterSwitchCandidate(nodes)
        if (masterSwitch != null && !masterSwitch.isCheckedCompat()) {
            val noWifiWarning = A11yNodeHelpers.findNodeByTextContains(nodes, currentLabels.noWifiClues) != null
            if (!masterSwitch.isEnabled || noWifiWarning) {
                val msg = "Connect to Wi-Fi first to enable Wireless debugging."
                AppNotifications.showAutoPairingNotification(service, msg)
                AppPrefs.setLastAccessibilityAction(service, msg)
                lastNavStepAtMs = now
                scheduleAutoPairingCheck(1_500L)
                return
            }

            lastNavStepAtMs = now
            masterSwitchClickAttempts++
            AppNotifications.showAutoPairingNotification(
                service,
                "Enabling Wireless debugging toggle (attempt $masterSwitchClickAttempts)..."
            )

            val toggled = A11yNodeHelpers.toggleMasterSwitch(service, masterSwitch, nodes, masterSwitchClickAttempts)
            Log.i(TAG, "Attempted enabling Wireless debugging switch (attempt $masterSwitchClickAttempts): $toggled")
            AppPrefs.setLastAccessibilityAction(
                service,
                "Enabling Wireless debugging toggle (attempt $masterSwitchClickAttempts)"
            )
            scheduleAutoPairingCheck(900L)
            return
        }

        val adbWifiEnabled = runCatching {
            Settings.Global.getInt(service.contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)
        if (!adbWifiEnabled && AdbConnectionManager.hasWriteSecureSettings(service)) {
            lastNavStepAtMs = now
            runCatching {
                Settings.Global.putInt(service.contentResolver, "adb_wifi_enabled", 1)
            }
            AppNotifications.showAutoPairingNotification(
                service,
                "Enabled Wireless debugging via secure settings; waiting for pairing option..."
            )
            scheduleAutoPairingCheck(1_000L)
            return
        }

        if (autoScrollCount < MAX_AUTO_SCROLLS) {
            val scrollable = A11yNodeHelpers.findBestScrollableContainer(nodes)
            if (scrollable != null) {
                lastNavStepAtMs = now
                autoScrollCount++
                scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                scheduleAutoPairingCheck(650L)
            } else {
                scheduleAutoPairingCheck(800L)
            }
        }
    }

    private fun handleDeveloperOptionsRow(wirelessDebugNode: AccessibilityNodeInfo, now: Long) {
        lastNavStepAtMs = now
        wirelessRowClickAttempts++
        val useGesture = wirelessRowClickAttempts >= 2
        AppNotifications.showAutoPairingNotification(
            service,
            "Opening Wireless debugging settings..."
        )
        val clicked = A11yNodeHelpers.tapRowWithGestureFallback(
            service = service,
            node = wirelessDebugNode,
            preferGesture = useGesture
        )
        val method = if (useGesture) "gesture" else "accessibility click"
        Log.i(TAG, "Tapped 'Wireless debugging' row via $method (attempt $wirelessRowClickAttempts): $clicked")
        AppPrefs.setLastAccessibilityAction(
            service,
            "Tapped Wireless debugging ($method, attempt $wirelessRowClickAttempts)"
        )
        scheduleAutoPairingCheck(750L)
    }

    private fun handleDeveloperOptionsScroll(nodes: List<AccessibilityNodeInfo>, now: Long) {
        if (autoScrollCount < MAX_AUTO_SCROLLS) {
            val scrollable = A11yNodeHelpers.findBestScrollableContainer(nodes)
            if (scrollable != null) {
                val currentSig = A11yNodeHelpers.computeVisibleTextSignature(nodes)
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
                    service,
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
            AppPrefs.stopAutoPairingSession(service)
            AppNotifications.cancelAutoPairingNotification(service)
            val msg = "Auto-pairing stopped: could not find 'Wireless debugging' in Developer Options."
            AppPrefs.setLastAccessibilityAction(service, msg)
            AppNotifications.postStatusNotification(service, "Auto-pairing stopped", msg)
        }
    }

    private fun extractPairingInfo(
        nodes: List<AccessibilityNodeInfo>,
        currentLabels: LocalizedA11yLabels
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

    companion object {
        private const val TAG = "AutoPairingState"
        private const val NAV_STEP_COOLDOWN_MS = 600L
        private const val MAX_AUTO_SCROLLS = 24
        private val SIX_DIGIT_REGEX = Regex("""\b(\d{6})\b""")
        private val IP_PORT_REGEX = Regex("""(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})""")
    }
}
