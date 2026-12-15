package anu.autotcpip

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
        val pairingDialogClues: List<String>
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var lastPromptHandledAtMs: Long = 0L
    private var lastNavStepAtMs: Long = 0L
    private var autoScrollCount: Int = 0
    private var scrollForward: Boolean = true
    private var lastScrollSignature: Int = 0
    private var wirelessRowClickAttempts: Int = 0
    private var pairCodeClickAttempts: Int = 0
    private var lastSessionDeadlineMs: Long = 0L

    private val isPairingRunning = AtomicBoolean(false)
    private var activePairingJob: Job? = null

    private val pendingNavScanRunnable = Runnable {
        if (!AdbConnectionManager.isAutoPairingActive(this)) return@Runnable
        val root = rootInActiveWindow ?: return@Runnable
        val pkg = root.packageName?.toString()
        val allNodes = collectNodes(root)
        if (isWirelessDebuggingNetworkPrompt(allNodes)) {
            handleNetworkAllowPrompt(allNodes, allowDuringActivePairing = true)
            return@Runnable
        }
        if (pkg == PKG_SETTINGS) {
            handleAutoPairingFlow(allNodes)
        }
    }

    @Volatile
    private var labels: LocalizedLabels? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isConnected = true
        reloadExternalLabels()
        Log.i(TAG, "WirelessAdbAccessibilityService connected")
        mainHandler.post {
            Toast.makeText(
                applicationContext,
                "Auto TCP/IP Accessibility Helper enabled",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        reloadExternalLabels()
    }

    private fun getLabels(): LocalizedLabels {
        return labels ?: reloadExternalLabels()
    }

    private fun reloadExternalLabels(): LocalizedLabels {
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
                    "adb_paired_devices_title",
                    "adb_wireless_ip_addr_title"
                ),
                listOf(
                    "use wireless debugging",
                    "pair device with qr code",
                    "paired devices",
                    "ip address & port"
                )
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
        return loaded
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
                    .replace(Regex("""%\d*\$?[sd]"""), "")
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg != PKG_SYSTEMUI && pkg != PKG_SETTINGS) return

        val root = rootInActiveWindow ?: return
        val allNodes = collectNodes(root)
        val autoPairingActive = AdbConnectionManager.isAutoPairingActive(this)

        // 1. Always check the Wireless Debugging network prompt first
        if (isWirelessDebuggingNetworkPrompt(allNodes)) {
            if (autoPairingActive || AdbConnectionManager.isAutoAllowDialogEnabled(this)) {
                handleNetworkAllowPrompt(allNodes, allowDuringActivePairing = autoPairingActive)
                return
            }
        }

        // 2. If user started Auto-Pair via Accessibility, automate Settings navigation & pairing
        if (autoPairingActive && (pkg == PKG_SETTINGS || root.packageName?.toString() == PKG_SETTINGS)) {
            handleAutoPairingFlow(allNodes)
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
            AdbConnectionManager.setLastAccessibilityAction(this, msg)
            lastPromptHandledAtMs = now
            return
        }

        val checkboxNode = findAlwaysAllowCheckbox(allNodes)
        val allowButton = findAllowButton(allNodes) ?: return

        lastPromptHandledAtMs = now

        if (checkboxNode != null && !checkboxNode.isChecked) {
            val checkedClick = clickNodeOrParent(checkboxNode)
            Log.i(TAG, "Clicked 'Always allow on this network' checkbox: $checkedClick")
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
                if (allowDuringActivePairing) {
                    scheduleAutoPairingCheck(600L)
                }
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
            if (allowDuringActivePairing) {
                scheduleAutoPairingCheck(600L)
            }
        }
    }

    private fun handleAutoPairingFlow(nodes: List<AccessibilityNodeInfo>) {
        if (isPairingRunning.get()) return

        val currentLabels = getLabels()

        // Reset state when a new auto-pairing session begins
        val prefs = applicationContext.getSharedPreferences("adb_prefs", MODE_PRIVATE)
        val currentDeadline = prefs.getLong("auto_pairing_deadline_ms", 0L)
        if (currentDeadline != lastSessionDeadlineMs) {
            lastSessionDeadlineMs = currentDeadline
            autoScrollCount = 0
            scrollForward = true
            lastScrollSignature = 0
            wirelessRowClickAttempts = 0
            pairCodeClickAttempts = 0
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
            // Re-scan once cooldown expires instead of silently dropping the event
            scheduleAutoPairingCheck((NAV_STEP_COOLDOWN_MS - elapsed) + 60L)
            return
        }

        // Step B: Are we on the "Wireless debugging" subpage?
        val pairWithCodeNode = findNodeByTextContains(nodes, currentLabels.pairWithCodeTitles)
        val isOnWirelessSubpage = pairWithCodeNode != null ||
            findNodeByTextContains(nodes, currentLabels.wirelessSubpageClues) != null

        if (isOnWirelessSubpage) {
            wirelessRowClickAttempts = 0
            if (pairWithCodeNode != null && isNodeOrParentEnabled(pairWithCodeNode)) {
                lastNavStepAtMs = now
                pairCodeClickAttempts++
                AdbConnectionManager.showProgressNotification(
                    this,
                    "Auto-pairing via Accessibility",
                    "Opening pairing code dialog..."
                )
                val clicked = tapRowWithGestureFallback(
                    node = pairWithCodeNode,
                    preferGesture = pairCodeClickAttempts >= 2
                )
                Log.i(TAG, "Tapped 'Pair device with pairing code' (attempt $pairCodeClickAttempts): $clicked")
                scheduleAutoPairingCheck(700L)
                return
            }

            // Wireless debugging master toggle is likely OFF -> turn it ON
            val offSwitch = findUncheckedMasterSwitch(nodes)
            if (offSwitch != null) {
                lastNavStepAtMs = now
                AdbConnectionManager.showProgressNotification(
                    this,
                    "Auto-pairing via Accessibility",
                    "Enabling Wireless debugging toggle..."
                )
                val clicked = clickNodeOrParent(offSwitch) || tapNodeCenterGesture(offSwitch)
                Log.i(TAG, "Clicked Wireless debugging master switch: $clicked")
                scheduleAutoPairingCheck(800L)
                return
            }

            // Otherwise scroll down slightly on the Wireless debugging page to reveal the pairing button
            if (autoScrollCount < MAX_AUTO_SCROLLS) {
                val scrollable = findBestScrollableContainer(nodes)
                if (scrollable != null) {
                    lastNavStepAtMs = now
                    autoScrollCount++
                    scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    scheduleAutoPairingCheck(550L)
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
            AdbConnectionManager.showProgressNotification(
                this,
                "Auto-pairing via Accessibility",
                "Opening Wireless debugging settings..."
            )
            val clicked = tapRowWithGestureFallback(
                node = wirelessDebugNode,
                preferGesture = useGesture
            )
            val method = if (useGesture) "gesture" else "accessibility click"
            Log.i(TAG, "Tapped 'Wireless debugging' row via $method (attempt $wirelessRowClickAttempts): $clicked")
            AdbConnectionManager.setLastAccessibilityAction(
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
                    // Hit the end of the list -> reverse scroll direction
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
                AdbConnectionManager.showProgressNotification(
                    this,
                    "Auto-pairing via Accessibility",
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
            AdbConnectionManager.stopAutoPairingSession(this)
            AdbConnectionManager.cancelProgressNotification(this)
            val msg = "Auto-pairing stopped: could not find 'Wireless debugging' in Developer Options."
            AdbConnectionManager.setLastAccessibilityAction(this, msg)
            AdbConnectionManager.postStatusNotification(this, "Auto-pairing stopped", msg)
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
            val match = Regex("""\b(\d{6})\b""").find(allText.joinToString(" "))
            code = match?.groupValues?.getOrNull(1)
        }
        if (code == null) return null

        // 2. Extract IP & port (prefer explicit ip_addr view ID)
        val ipPortRegex = Regex("""(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})""")
        val idIpText = nodes.firstOrNull {
            it.viewIdResourceName?.lowercase(Locale.ROOT)?.contains("ip_addr") == true
        }?.text?.toString().orEmpty()

        val ipMatch = ipPortRegex.find(idIpText)
            ?: allText.firstNotNullOfOrNull { ipPortRegex.find(it) }
            ?: return null

        val host = ipMatch.groupValues[1]
        val port = ipMatch.groupValues[2].toIntOrNull() ?: return null
        if (port !in 1..65535) return null

        return PairingInfo(host = host, port = port, code = code)
    }

    private fun startBackgroundPairing(host: String, port: Int, code: String) {
        if (!isPairingRunning.compareAndSet(false, true)) return

        Log.i(TAG, "Detected pairing dialog ($host:$port). Starting automated pairing...")
        AdbConnectionManager.showProgressNotification(
            this,
            "Auto-pairing via Accessibility",
            "Pairing with $host:$port..."
        )

        activePairingJob = serviceScope.launch {
            val manager = AdbConnectionManager.getInstance(applicationContext)
            try {
                var paired = runCatching { manager.pair(host, port, code) }.getOrDefault(false)
                if (!paired && host != "127.0.0.1") {
                    paired = runCatching { manager.pair("127.0.0.1", port, code) }.getOrDefault(false)
                }

                if (!paired) {
                    val msg = "Auto-pairing failed on $host:$port."
                    AdbConnectionManager.setLastAccessibilityAction(applicationContext, msg)
                    AdbConnectionManager.postStatusNotification(
                        applicationContext,
                        "Auto-pairing failed",
                        msg
                    )
                    return@launch
                }

                AdbConnectionManager.setPaired(applicationContext, true)
                AdbConnectionManager.showProgressNotification(
                    applicationContext,
                    "Auto-pairing via Accessibility",
                    "Paired! Granting permissions and setting adb timeout..."
                )

                val setup = AdbConnectionManager.applyPostPairingSetup(applicationContext)
                val summary = "Auto-paired: ${setup.detail}"
                AdbConnectionManager.setLastAccessibilityAction(applicationContext, summary)
                AdbConnectionManager.postStatusNotification(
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
            } catch (e: CancellationException) {
                Log.i(TAG, "Auto-pairing job cancelled.")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Auto-pairing error", e)
                val msg = "Auto-pairing error: ${e.message ?: "Unknown error"}"
                AdbConnectionManager.setLastAccessibilityAction(applicationContext, msg)
                AdbConnectionManager.postStatusNotification(
                    applicationContext,
                    "Auto-pairing error",
                    msg
                )
            } finally {
                runCatching { manager.disconnect() }
                AdbConnectionManager.stopAutoPairingSession(applicationContext)
                AdbConnectionManager.cancelProgressNotification(applicationContext)
                isPairingRunning.set(false)
            }
        }
    }

    private fun cancelPairingInternal() {
        mainHandler.removeCallbacks(pendingNavScanRunnable)
        activePairingJob?.cancel()
        activePairingJob = null
        isPairingRunning.set(false)
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        cancelPairingInternal()
        isConnected = false
        if (instance === this) {
            instance = null
        }
        mainHandler.removeCallbacksAndMessages(null)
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
        while (current != null && depth < 4) {
            val id = current.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
            val cls = current.className?.toString()?.lowercase(Locale.ROOT).orEmpty()
            if (id.contains("action_bar") ||
                id.contains("toolbar") ||
                id.contains("collapsing_toolbar") ||
                cls.contains("toolbar")
            ) {
                return true
            }
            current = current.parent
            depth++
        }
        return false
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

        // 1. Exact label match on visible non-toolbar node (prefer android:id/title)
        val exactMatches = nodes.filter { node ->
            val label = nodeLabel(node)
            label.isNotEmpty() && targetsLower.any { it == label } && isValidCandidate(node)
        }
        exactMatches.firstOrNull { it.viewIdResourceName == "android:id/title" }?.let { return it }
        exactMatches.firstOrNull()?.let { return it }

        // 2. Fallback: short label containing target (excluding subpage toggle text or long summaries)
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

    private fun findUncheckedMasterSwitch(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        return nodes.firstOrNull { node ->
            val cls = node.className?.toString().orEmpty()
            val isSwitch = node.isCheckable ||
                cls.endsWith("Switch") ||
                cls.endsWith("SwitchCompat") ||
                cls.endsWith("MaterialSwitch")
            isSwitch && node.isVisibleToUser && node.isEnabled && !node.isChecked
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

        // Strongly prefer vertical RecyclerView / ListView over horizontal or outer containers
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
        while (current != null && depth < 4) {
            if (!current.isEnabled) return false
            current = current.parent
            depth++
        }
        return true
    }

    private fun containsToggleDescendant(root: AccessibilityNodeInfo): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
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
                n.getChild(i)?.let { stack.add(it) }
            }
        }
        return false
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
        var current: AccessibilityNodeInfo? = node
        var depth = 0

        while (current != null && depth < 6) {
            val cls = current.className?.toString().orEmpty()
            val isToggleWidget = current.isCheckable ||
                cls.endsWith("Switch") ||
                cls.endsWith("SwitchCompat") ||
                cls.endsWith("MaterialSwitch") ||
                cls.endsWith("CheckBox") ||
                cls.endsWith("CompoundButton")

            if (!isToggleWidget && current.isClickable && current.isEnabled) {
                // First priority: left-side clickable container that does NOT wrap the right-side Switch
                if (!containsToggleDescendant(current)) {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true
                    }
                } else if (fallbackRowCandidate == null) {
                    fallbackRowCandidate = current
                }
            }
            current = current.parent
            depth++
        }

        // Second priority: clickable row container (e.g., PrimarySwitchPreference itemView)
        if (fallbackRowCandidate != null &&
            fallbackRowCandidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        ) {
            return true
        }

        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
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

        val looksLikeWirelessPrompt = hasWirelessId ||
            matchesWirelessTitle ||
            (matchesAlwaysAllow && (matchesWirelessRow ||
                combinedText.contains("bssid") ||
                combinedText.contains("ssid") ||
                combinedText.contains("this network"))) ||
            (matchesWirelessRow &&
                (combinedText.contains("this network") ||
                    combinedText.contains("bssid") ||
                    combinedText.contains("ssid")))

        if (!looksLikeWirelessPrompt) return false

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
        private const val PKG_SYSTEMUI = "com.android.systemui"
        private const val PKG_SETTINGS = "com.android.settings"
        private const val PROMPT_COOLDOWN_MS = 1_500L
        private const val NAV_STEP_COOLDOWN_MS = 600L
        private const val MAX_AUTO_SCROLLS = 24

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        private var instance: WirelessAdbAccessibilityService? = null

        fun cancelActiveAutoPairing() {
            instance?.cancelPairingInternal()
        }
    }
}
