package anu.autotcpip.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale

internal class RelevantWindowSnapshot(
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

internal fun AccessibilityNodeInfo.isCheckedCompat(): Boolean {
    return if (Build.VERSION.SDK_INT >= 36) {
        getChecked() == AccessibilityNodeInfo.CHECKED_STATE_TRUE
    } else {
        @Suppress("DEPRECATION")
        isChecked
    }
}

internal object A11yNodeHelpers {

    private const val TAG = "A11yNodeHelpers"

    fun recycleNodeCompat(node: AccessibilityNodeInfo?) {
        if (node == null || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        @Suppress("DEPRECATION")
        runCatching { node.recycle() }
    }

    fun collectRelevantWindowNodes(service: AccessibilityService): RelevantWindowSnapshot {
        val windowsNodes = ArrayList<List<AccessibilityNodeInfo>>()
        var activeSettingsNodes: List<AccessibilityNodeInfo>? = null

        val activeRoot = service.rootInActiveWindow
        var activeRootCollected = false
        if (activeRoot != null) {
            val activePkg = activeRoot.packageName?.toString()
            if (activePkg == LocalizedA11yLabelsLoader.PKG_SYSTEMUI ||
                activePkg == LocalizedA11yLabelsLoader.PKG_SETTINGS
            ) {
                val collected = collectNodes(activeRoot)
                windowsNodes.add(collected)
                activeRootCollected = true
                if (activePkg == LocalizedA11yLabelsLoader.PKG_SETTINGS) {
                    activeSettingsNodes = collected
                }
            }
        }

        val liveWindows = runCatching { service.windows.orEmpty() }.getOrDefault(emptyList())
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
                if (winPkg == LocalizedA11yLabelsLoader.PKG_SYSTEMUI ||
                    winPkg == LocalizedA11yLabelsLoader.PKG_SETTINGS
                ) {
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

    fun isIgnoredSystemUiChromeEvent(event: AccessibilityEvent): Boolean {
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

    fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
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

    fun computeVisibleTextSignature(nodes: List<AccessibilityNodeInfo>): Int {
        return nodes
            .asSequence()
            .filter { it.isVisibleToUser }
            .mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .take(25)
            .joinToString("|")
            .hashCode()
    }

    fun isInsideToolbarOrHeader(node: AccessibilityNodeInfo): Boolean {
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

    fun hasToolbarTitle(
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

    fun findWirelessDebuggingRowNode(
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

    fun findNodeByTextContains(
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

    fun findBestScrollableContainer(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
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

    fun isNodeOrParentEnabled(node: AccessibilityNodeInfo): Boolean {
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

    fun containsToggleDescendant(root: AccessibilityNodeInfo): Boolean {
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

    fun tapRowWithGestureFallback(
        service: AccessibilityService,
        node: AccessibilityNodeInfo,
        preferGesture: Boolean
    ): Boolean {
        if (preferGesture && tapNodeCenterGesture(service, node)) {
            return true
        }
        if (clickRowAvoidingSwitch(node)) {
            return true
        }
        return tapNodeCenterGesture(service, node)
    }

    fun clickRowAvoidingSwitch(node: AccessibilityNodeInfo): Boolean {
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

    fun tapNodeCenterGesture(service: AccessibilityService, node: AccessibilityNodeInfo): Boolean {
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
            service.dispatchGesture(gesture, null, null)
        }.onFailure { err ->
            Log.w(TAG, "Gesture tap failed at ($x, $y): ${err.message}")
        }.getOrDefault(false)
    }

    fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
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

    fun toggleMasterSwitch(
        service: AccessibilityService,
        switchNode: AccessibilityNodeInfo,
        allNodes: List<AccessibilityNodeInfo>,
        attempt: Int
    ): Boolean {
        val switchBar = findMainSwitchBarContainer(switchNode, allNodes)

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
            return tapNodeCenterGesture(service, switchNode)
        }

        if (attempt == 2) {
            if (tapNodeCenterGesture(service, switchNode)) return true
            if (switchBar != null && tapNodeCenterGesture(service, switchBar)) return true
            return clickNodeOrParent(switchNode)
        }

        return if (attempt % 2 == 1 && switchBar != null) {
            tapNodeCenterGesture(service, switchBar) || tapNodeCenterGesture(service, switchNode)
        } else {
            tapNodeCenterGesture(service, switchNode) || clickNodeOrParent(switchNode)
        }
    }

    fun findMainSwitchBarContainer(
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

    fun findMasterSwitchCandidate(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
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
            return nodes.firstOrNull { node ->
                val id = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
                node.isVisibleToUser &&
                    (id.contains("main_switch_bar") || id.contains("switch_bar"))
            }
        }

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
}
