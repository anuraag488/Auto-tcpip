package anu.autotcpip.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import anu.autotcpip.AppNotifications
import anu.autotcpip.AppPrefs
import java.util.Locale

internal class WirelessNetworkPromptHandler(
    private val service: AccessibilityService,
    private val mainHandler: Handler,
    private val getLabels: () -> LocalizedA11yLabels,
    private val isServiceConnected: () -> Boolean,
    private val scheduleAutoPairingCheck: (Long) -> Unit
) {

    private var lastPromptHandledAtMs: Long = 0L
    private var pendingAllowTapRunnable: Runnable? = null

    fun clearPending() {
        pendingAllowTapRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAllowTapRunnable = null
    }

    fun isWirelessDebuggingNetworkPrompt(nodes: List<AccessibilityNodeInfo>): Boolean {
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

    fun handleNetworkAllowPrompt(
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
            AppPrefs.setLastAccessibilityAction(service, msg)
            lastPromptHandledAtMs = now
            return
        }

        val checkboxNode = findAlwaysAllowCheckbox(allNodes)
        val allowButton = findAllowButton(allNodes) ?: return

        lastPromptHandledAtMs = now

        if (allowDuringActivePairing) {
            AppNotifications.showAutoPairingNotification(
                service,
                "Allowing Wireless debugging on this Wi-Fi network..."
            )
        }

        if (checkboxNode != null && !checkboxNode.isCheckedCompat()) {
            val checkedClick = A11yNodeHelpers.clickNodeOrParent(checkboxNode) ||
                A11yNodeHelpers.tapNodeCenterGesture(service, checkboxNode)
            Log.i(TAG, "Clicked 'Always allow on this network' checkbox: $checkedClick")
            pendingAllowTapRunnable?.let { mainHandler.removeCallbacks(it) }
            val tapRunnable = Runnable {
                pendingAllowTapRunnable = null
                if (!isServiceConnected()) return@Runnable
                val snapshot = A11yNodeHelpers.collectRelevantWindowNodes(service)
                try {
                    val freshNodes = snapshot.windowNodeLists
                        .firstOrNull { isWirelessDebuggingNetworkPrompt(it) }
                        ?: return@Runnable
                    val freshAllow = findAllowButton(freshNodes) ?: return@Runnable
                    val allowed = A11yNodeHelpers.clickNodeOrParent(freshAllow) ||
                        A11yNodeHelpers.tapNodeCenterGesture(service, freshAllow)
                    val msg = if (allowed) {
                        "Allowed on $matchedNetwork (checked Always allow)"
                    } else {
                        "Checkbox clicked on $matchedNetwork, but Allow tap failed"
                    }
                    Log.i(TAG, msg)
                    AppPrefs.setLastAccessibilityAction(service, msg)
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
            val allowed = A11yNodeHelpers.clickNodeOrParent(allowButton) ||
                A11yNodeHelpers.tapNodeCenterGesture(service, allowButton)
            val msg = if (allowed) {
                "Allowed on $matchedNetwork"
            } else {
                "Failed tapping Allow on $matchedNetwork"
            }
            Log.i(TAG, msg)
            AppPrefs.setLastAccessibilityAction(service, msg)
            if (allowDuringActivePairing) {
                scheduleAutoPairingCheck(700L)
            }
        }
    }

    private fun findTrustedNetworkMatch(nodes: List<AccessibilityNodeInfo>): String? {
        if (AppPrefs.isAllowAnyWifi(service)) {
            return "any Wi-Fi"
        }

        val trustedEntries = AppPrefs.getTrustedWifiEntries(service)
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

    companion object {
        private const val TAG = "WirelessPromptHandler"
        private const val PROMPT_COOLDOWN_MS = 1_500L
    }
}
