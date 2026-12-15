package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WirelessAdbAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastHandledAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        Log.i(TAG, "WirelessAdbAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!AdbConnectionManager.isAutoAllowDialogEnabled(this)) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg != "com.android.systemui" && pkg != "com.android.settings") return

        val now = SystemClock.elapsedRealtime()
        if (now - lastHandledAtMs < COOLDOWN_MS) return

        val root = rootInActiveWindow ?: return
        val allNodes = collectNodes(root)
        if (!isWirelessDebuggingNetworkPrompt(allNodes)) return

        val matchedNetwork = findTrustedNetworkMatch(allNodes)
        if (matchedNetwork == null) {
            val msg = "Skipped prompt: Wi-Fi not in trusted list"
            Log.i(TAG, msg)
            AdbConnectionManager.setLastAccessibilityAction(this, msg)
            lastHandledAtMs = now
            return
        }

        val checkboxNode = findAlwaysAllowCheckbox(allNodes)
        val allowButton = findAllowButton(allNodes)
        if (allowButton == null) return

        lastHandledAtMs = now

        if (checkboxNode != null && !checkboxNode.isChecked) {
            val checkedClick = clickNodeOrParent(checkboxNode)
            Log.i(TAG, "Clicked 'Always allow on this network' checkbox: $checkedClick")
            // Give the dialog a brief moment to register the checkbox state before tapping Allow
            mainHandler.postDelayed({
                val freshRoot = rootInActiveWindow ?: return@postDelayed
                val freshNodes = collectNodes(freshRoot)
                val freshAllow = findAllowButton(freshNodes) ?: return@postDelayed
                val allowed = clickNodeOrParent(freshAllow)
                val msg = if (allowed) {
                    "Allowed on $matchedNetwork (checked Always allow)"
                } else {
                    "Checkbox clicked on $matchedNetwork, but Allow tap failed"
                }
                Log.i(TAG, msg)
                AdbConnectionManager.setLastAccessibilityAction(this, msg)
            }, 180L)
        } else {
            val allowed = clickNodeOrParent(allowButton)
            val msg = if (allowed) {
                "Allowed on $matchedNetwork"
            } else {
                "Failed tapping Allow on $matchedNetwork"
            }
            Log.i(TAG, msg)
            AdbConnectionManager.setLastAccessibilityAction(this, msg)
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        isConnected = false
        mainHandler.removeCallbacksAndMessages(null)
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

    private fun isWirelessDebuggingNetworkPrompt(nodes: List<AccessibilityNodeInfo>): Boolean {
        val combinedText = nodes
            .mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .lowercase()

        val hasWirelessId = nodes.any { node ->
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            id.contains("adb_wireless") || id.contains("wireless_debug")
        }

        // Guard against clicking the USB debugging RSA prompt by mistake
        val looksLikeUsbPrompt = combinedText.contains("usb debugging") ||
            combinedText.contains("rsa key fingerprint")
        if (looksLikeUsbPrompt && !combinedText.contains("wireless debugging")) {
            return false
        }

        val looksLikeWirelessPrompt = hasWirelessId ||
            (combinedText.contains("wireless debugging") &&
                (combinedText.contains("this network") ||
                    combinedText.contains("always allow on this network") ||
                    combinedText.contains("bssid") ||
                    combinedText.contains("ssid")))

        if (!looksLikeWirelessPrompt) return false

        // Must have an Allow positive button (and normally the Always allow checkbox)
        return findAllowButton(nodes) != null && findAlwaysAllowCheckbox(nodes) != null
    }

    private fun findTrustedNetworkMatch(nodes: List<AccessibilityNodeInfo>): String? {
        if (AdbConnectionManager.isAllowAnyWifi(this)) {
            return "any Wi-Fi"
        }

        val trustedEntries = AdbConnectionManager.getTrustedWifiEntries(this)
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
                // Match AOSP lines like "Network name (SSID): MyWiFi" or "BSSID: aa:bb:cc:dd:ee:ff"
                val afterColon = line.substringAfter(':', "").trim().trim('"')
                if (afterColon.equals(normalizedEntry, ignoreCase = true)) {
                    return@any true
                }
                // Match quoted SSID embedded inside a sentence
                line.contains("\"$normalizedEntry\"", ignoreCase = true)
            }
            if (matched) return normalizedEntry
        }

        return null
    }

    private fun findAlwaysAllowCheckbox(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        return nodes.firstOrNull { node ->
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.lowercase().orEmpty()
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            (node.isCheckable || cls.endsWith("CheckBox") || cls.endsWith("CompoundButton")) &&
                (text.contains("always allow") ||
                    id.contains("always_allow") ||
                    id.contains("checkbox") ||
                    text.isNotEmpty())
        } ?: nodes.firstOrNull { node ->
            node.isCheckable || node.className?.toString().orEmpty().endsWith("CheckBox")
        }
    }

    private fun findAllowButton(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        // 1. Prefer AlertDialog positive button (works across all device languages)
        nodes.firstOrNull { node ->
            node.viewIdResourceName == "android:id/button1" && node.isEnabled
        }?.let { return it }

        // 2. Fallback to an enabled Button labeled "Allow"
        return nodes.firstOrNull { node ->
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            node.isEnabled &&
                (cls.endsWith("Button") || node.isClickable) &&
                text.equals("Allow", ignoreCase = true)
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable && current.isEnabled) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    companion object {
        private const val TAG = "WirelessAdbA11y"
        private const val COOLDOWN_MS = 1_500L

        @Volatile
        var isConnected: Boolean = false
            private set
    }
}
