package io.github.mangi.nexo.agent.accessibility

import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

sealed interface AccessibilityNodeValidation {
    data class Valid(val indexedNode: IndexedNode) : AccessibilityNodeValidation
    data class Invalid(val result: NodeActionResult) : AccessibilityNodeValidation
}

/**
 * Semantic accessibility node tree collector, display root resolver, snapshot
 * generator, and identity freshness validator extracted from the Android accessibility service.
 */
class AccessibilityNodeTreeCollector(
    private val service: AccessibilityNodeHost,
) {
    private data class NodeTraversalState(
        val maxVisitedNodes: Int,
        val activePath: MutableSet<AccessibilityNodeInfo> = hashSetOf(),
        var visitedNodes: Int = 0,
        var truncated: Boolean = false,
    )

    fun captureNodeSnapshot(
        maxNodes: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
        cacheSnapshot: Boolean = true,
    ): NodeSnapshot? = service.runOnMainSync {
        val startedAt = SystemClock.elapsedRealtime()
        val roots = rootsOnDisplay(displayId)
        val root = roots.firstOrNull() ?: return@runOnMainSync null
        val nodeLimit = maxNodes.coerceIn(1, 120)
        val indexedNodes = mutableListOf<IndexedNode>()
        val traversal = NodeTraversalState(
            maxVisitedNodes = (nodeLimit * UI_TREE_VISIT_MULTIPLIER)
                .coerceIn(MIN_UI_TREE_VISITED_NODES, MAX_UI_TREE_VISITED_NODES),
        )
        for (windowRoot in roots) {
            if (indexedNodes.size >= nodeLimit) break
            collectNodes(
                node = windowRoot,
                out = indexedNodes,
                maxNodes = nodeLimit,
                depth = 0,
                traversal = traversal,
            )
        }
        NodeSnapshot(
            id = "o${SNAPSHOT_IDS.incrementAndGet()}",
            serviceToken = service.serviceToken,
            packageName = root.packageName?.toString().orEmpty(),
            windowId = root.windowId,
            contentGeneration = service.windowContentGeneration(root.windowId),
            capturedAtElapsedMs = startedAt,
            truncated = traversal.truncated,
            indexedNodes = indexedNodes.toList(),
            displayId = displayId,
        ).also { snapshot ->
            if (cacheSnapshot) service.cacheSnapshot(snapshot)
            AndroidAgentLogger.debug {
                "Agent accessibility action=observe_tree observation=${snapshot.id} " +
                    "display=$displayId windows=${roots.size} nodes=${snapshot.nodes.size} visited=${traversal.visitedNodes} " +
                    "truncated=${traversal.truncated} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}"
            }
        }
    }

    fun queryMainText(
        query: TextWaitQuery,
        previous: Long?,
        waitMs: Long,
        textWaitSignal: TextWaitSignal,
    ): TextWaitSample? {
        if (Looper.myLooper() == Looper.getMainLooper() || !service.isCurrentInstance()) return null
        val revision = textWaitSignal.beforeScan(previous, waitMs, Display.DEFAULT_DISPLAY)
        if (!service.isCurrentInstance()) return null
        val root = service.platformService.rootInActiveWindow
        val mainDisplay = Display.DEFAULT_DISPLAY
        val rootDisplay = root?.window?.displayId
        val onMainDisplay = rootDisplay == mainDisplay || (root != null && rootDisplay == null &&
            service.platformService.windows.orEmpty().any { it.displayId == mainDisplay && it.id == root.windowId })
        val nodes = mutableListOf<IndexedNode>()
        if (root != null && onMainDisplay) {
            val limit = 120
            val traversal = NodeTraversalState(
                (limit * UI_TREE_VISIT_MULTIPLIER).coerceIn(MIN_UI_TREE_VISITED_NODES, MAX_UI_TREE_VISITED_NODES),
            )
            collectNodes(root, nodes, limit, 0, traversal)
        }
        if (!service.isCurrentInstance()) return null
        return TextWaitSample(
            revision = revision,
            allowShellFallback = nodes.isEmpty() && (root == null || onMainDisplay),
            match = nodes.firstOrNull { query.matches(it.text, it.desc) }?.toUiNode(),
        )
    }

    fun rootsOnDisplay(displayId: Int): List<AccessibilityNodeInfo> {
        val primary = activeRootOnDisplay(displayId)
        val displayWindows = runCatching {
            if (displayId == Display.DEFAULT_DISPLAY) service.platformService.windows else service.platformService.windowsOnAllDisplays.get(displayId)
        }.getOrNull().orEmpty()
        if (displayWindows.isEmpty()) return listOfNotNull(primary)
        val extras = displayWindows
            .filter {
                it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
            }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isFocused || it.isActive)
                }
                    .thenByDescending { it.isFocused || it.isActive }
                    .thenByDescending { it.layer },
            )
            .mapNotNull { runCatching { it.root }.getOrNull() }
        val result = ArrayList<AccessibilityNodeInfo>(4)
        val seenWindowIds = HashSet<Int>(4)
        if (primary != null && seenWindowIds.add(primary.windowId)) {
            result += primary
        }
        for (root in extras) {
            if (result.size >= 4) break
            if (seenWindowIds.add(root.windowId)) result += root
        }
        return result
    }

    fun activeRootOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        if (displayId == Display.DEFAULT_DISPLAY) {
            return service.platformService.rootInActiveWindow
        }
        val displayWindows = runCatching {
            service.platformService.windowsOnAllDisplays.get(displayId)
        }.getOrNull().orEmpty()
        if (displayWindows.isEmpty()) return null
        val sorted = displayWindows
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .sortedWith(
                compareByDescending<AccessibilityWindowInfo> {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isFocused || it.isActive)
                }
                    .thenByDescending { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .thenByDescending { it.isFocused || it.isActive }
                    .thenByDescending { it.layer },
            )
        for (window in sorted) {
            val root = runCatching { window.root }.getOrNull()
            if (root != null) return root
        }
        return null
    }

    fun validateNode(
        snapshot: NodeSnapshot,
        index: Int,
    ): AccessibilityNodeValidation {
        if (snapshot.serviceToken != service.serviceToken) {
            return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("SERVICE_RECONNECTED", "无障碍服务已重连，请重新观察屏幕"),
            )
        }
        val indexed = snapshot.indexedNodes.firstOrNull { it.index == index }
            ?: return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("INVALID_NODE_INDEX", "观察快照中不存在节点 index=$index"),
            )
        val activeRoot = activeRootOnDisplay(snapshot.displayId)
            ?: return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("STALE_WINDOW", "当前活动窗口不可访问，请重新观察屏幕"),
            )
        val activePackage = activeRoot.packageName?.toString().orEmpty()
        if (activeRoot.windowId != snapshot.windowId || activePackage != snapshot.packageName) {
            return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("STALE_WINDOW", "活动窗口已经变化，请重新观察屏幕"),
            )
        }
        if (service.windowContentGeneration(snapshot.windowId) != snapshot.contentGeneration &&
            !snapshot.hasUnambiguousIdentity(indexed)
        ) {
            // Re-scan the live tree rather than assuming a truncated observation was unique.
            // Keep the original node and location so approval still describes the dispatched target.
            val live = captureNodeSnapshot(120, snapshot.displayId, cacheSnapshot = false)
            val candidates = live?.indexedNodes?.filter(indexed::sameSemanticIdentity).orEmpty()
            val match = candidates.singleOrNull()
            if (!AccessibilityIdentityFreshnessPolicy.canConfirmLiveIdentity(
                    hasStrongIdentity = indexed.hasStrongIdentity(),
                    completeScan = live != null && !live.truncated && live.indexedNodes.size < 120,
                    identityMatchCount = candidates.size,
                    sameBounds = match != null && match.bounds == indexed.bounds,
                    sameActionTargets = match != null &&
                        match.clickTarget?.identity == indexed.clickTarget?.identity &&
                        match.longClickTarget?.identity == indexed.longClickTarget?.identity &&
                        match.scrollTarget?.identity == indexed.scrollTarget?.identity,
                )) {
                return AccessibilityNodeValidation.Invalid(
                    NodeActionResult.failure("STALE_CONTENT", "窗口内容已经变化，请重新观察屏幕"),
                )
            }
        }
        val node = indexed.node
        if (!runCatching { node.refresh() }.getOrDefault(false)) {
            return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("STALE_NODE", "目标节点已经失效，请重新观察屏幕"),
            )
        }
        if (!indexed.identityMatches(node)) {
            return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("IDENTITY_CHANGED", "目标节点内容或身份已经变化，请重新观察屏幕"),
            )
        }
        if (!node.isVisibleToUser || !node.isEnabled) {
            return AccessibilityNodeValidation.Invalid(
                NodeActionResult.failure("NODE_NOT_ACTIONABLE", "目标节点当前不可见或不可用"),
            )
        }
        return AccessibilityNodeValidation.Valid(indexed)
    }

    internal fun relocateClickNode(snapshot: NodeSnapshot, index: Int): IndexedNode? {
        val original = snapshot.indexedNodes.firstOrNull { it.index == index } ?: return null
        if (original.password || original.editable || !original.hasStrongIdentity()) return null
        if (snapshot.serviceToken != service.serviceToken) return null
        val root = activeRootOnDisplay(snapshot.displayId) ?: return null
        if (root.windowId != snapshot.windowId || root.packageName?.toString() != snapshot.packageName) return null
        val live = captureNodeSnapshot(120, snapshot.displayId, cacheSnapshot = false) ?: return null
        if (live.truncated || live.indexedNodes.size >= 120 || live.windowId != snapshot.windowId) return null
        val matchIndex = AccessibilityClickRelocationPolicy.select(
            original.relocationCandidate(), live.indexedNodes.map { it.relocationCandidate() },
        ) ?: return null
        val match = live.indexedNodes[matchIndex]
        if (match.uniqueId != original.uniqueId || match.checked != original.checked ||
            match.selected != original.selected || match.hint != original.hint || !match.enabled ||
            match.clickTarget?.identity != original.clickTarget?.identity) return null
        val selfTarget = original.clickTarget?.node == original.node && match.clickTarget?.node == match.node
        if (!selfTarget && original.clickTarget?.node != match.clickTarget?.node) return null
        val target = match.clickTarget ?: return null
        if (target.resolveFor(match.node) == null || !match.node.isVisibleToUser || !match.node.isEnabled) return null
        return match
    }

    internal fun unchangedExpandTarget(snapshot: NodeSnapshot, original: IndexedNode): Boolean {
        if (snapshot.truncated || snapshot.indexedNodes.size >= 120) return false
        val live = captureNodeSnapshot(120, snapshot.displayId, cacheSnapshot = false) ?: return false
        if (live.truncated || live.indexedNodes.size >= 120 || live.serviceToken != snapshot.serviceToken ||
            live.windowId != snapshot.windowId || live.packageName != snapshot.packageName ||
            live.contentGeneration != snapshot.contentGeneration || live.nodes != snapshot.nodes) return false
        val match = live.indexedNodes.filter(original::sameSemanticIdentity).singleOrNull() ?: return false
        if (match.uniqueId != original.uniqueId || match.bounds != original.bounds ||
            match.hint != original.hint || match.checked != original.checked ||
            match.clickTarget?.identity != original.clickTarget?.identity) return false
        val node = match.node
        return node.isVisibleToUser && node.isEnabled && match.isSafeExpandTarget() &&
            !clippedNodeBounds(node, snapshot.displayId).isEmpty
    }

    internal fun IndexedNode.isSafeExpandTarget(): Boolean {
        val actions = node.supportedActionIds()
        return AccessibilitySilentExpandPolicy.eligible(
            text, desc, AccessibilityNodeInfo.ACTION_EXPAND in actions,
            AccessibilityNodeInfo.ACTION_COLLAPSE in actions, clickTarget?.node == node,
            node.isCheckable, node.isSelected, node.isEditable, node.isPassword, node.isLongClickable,
        )
    }

    private fun IndexedNode.relocationCandidate() = AccessibilityClickRelocationPolicy.Candidate(
        windowId, packageName, className, viewId, text, desc, password, editable,
        bounds.left, bounds.top, bounds.right, bounds.bottom,
    )

    fun findNode(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        val visited = hashSetOf<AccessibilityNodeInfo>()
        queue.addLast(node to 0)
        while (queue.isNotEmpty() && visited.size < MAX_FOCUS_SEARCH_NODES) {
            val (current, depth) = queue.removeFirst()
            if (!visited.add(current)) continue
            if (predicate(current)) return current
            if (depth >= MAX_UI_TREE_DEPTH) continue
            for (childIndex in 0 until current.childCount) {
                val child = runCatching { current.getChild(childIndex) }.getOrNull() ?: continue
                queue.addLast(child to depth + 1)
            }
        }
        return null
    }

    fun clippedNodeBounds(
        node: AccessibilityNodeInfo,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): Rect {
        val bounds = node.boundsInScreenRect()
        val size = service.displaySize(displayId)
        if (size != null) {
            if (!bounds.intersect(0, 0, size.first, size.second)) bounds.setEmpty()
        }
        return bounds
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<IndexedNode>,
        maxNodes: Int,
        depth: Int,
        traversal: NodeTraversalState,
        clickableAncestor: NodeActionTarget? = null,
        longClickableAncestor: NodeActionTarget? = null,
        scrollableAncestor: NodeActionTarget? = null,
    ) {
        if (out.size >= maxNodes) {
            traversal.truncated = true
            return
        }
        if (depth > MAX_UI_TREE_DEPTH || traversal.visitedNodes >= traversal.maxVisitedNodes) {
            traversal.truncated = true
            return
        }
        if (!traversal.activePath.add(node)) {
            traversal.truncated = true
            return
        }
        traversal.visitedNodes++
        try {
            val visible = node.isVisibleToUser
            if (depth > 0 && !visible) return
            val bounds = node.boundsInScreenRect()
            val text = node.realText().take(120)
            val hint = node.hintText?.toString().orEmpty().take(60)
            val desc = node.contentDescription?.toString().orEmpty().take(120)
            val clickable = node.isClickable
            val longClickable = node.isLongClickable
            val focused = node.isFocused
            val editable = node.isEditable
            val password = node.isPassword
            val enabled = node.isEnabled
            val clickTarget = if (clickable && enabled) {
                NodeActionTarget.capture(node)
            } else {
                clickableAncestor
            }
            val longClickTarget = if (longClickable && enabled) {
                NodeActionTarget.capture(node)
            } else {
                longClickableAncestor
            }
            val hasScrollCapability = enabled && node.hasScrollCapability()
            val scrollTarget = if (hasScrollCapability) {
                NodeActionTarget.capture(node)
            } else {
                scrollableAncestor
            }
            val useful = text.isNotBlank() || desc.isNotBlank() || clickable ||
                longClickable || hasScrollCapability || focused || editable
            if (visible && bounds.width() > 2 && bounds.height() > 2 && useful) {
                out += IndexedNode(
                    index = out.size,
                    node = node,
                    uniqueId = node.uniqueId.orEmpty(),
                    windowId = node.windowId,
                    text = text,
                    desc = desc,
                    className = node.className?.toString().orEmpty(),
                    packageName = node.packageName?.toString().orEmpty(),
                    viewId = node.viewIdResourceName.orEmpty(),
                    bounds = Rect(bounds),
                    clickable = clickable,
                    longClickable = longClickable,
                    scrollable = scrollTarget != null,
                    focused = focused,
                    editable = editable,
                    password = password,
                    enabled = enabled,
                    checked = node.isCheckable.takeIf { it }?.let { node.isChecked },
                    selected = node.isSelected,
                    hint = hint,
                    clickTarget = clickTarget,
                    longClickTarget = longClickTarget,
                    scrollTarget = scrollTarget,
                )
            }
            for (index in 0 until node.childCount) {
                if (out.size >= maxNodes || traversal.visitedNodes >= traversal.maxVisitedNodes) {
                    traversal.truncated = true
                    return
                }
                val child = runCatching { node.getChild(index) }.getOrNull() ?: continue
                collectNodes(
                    node = child,
                    out = out,
                    maxNodes = maxNodes,
                    depth = depth + 1,
                    traversal = traversal,
                    clickableAncestor = clickTarget,
                    longClickableAncestor = longClickTarget,
                    scrollableAncestor = scrollTarget,
                )
            }
        } finally {
            traversal.activePath.remove(node)
        }
    }

    companion object {
        const val MAX_UI_TREE_DEPTH = 24
        private const val UI_TREE_VISIT_MULTIPLIER = 8
        private const val MIN_UI_TREE_VISITED_NODES = 128
        private const val MAX_UI_TREE_VISITED_NODES = 960
        private const val MAX_FOCUS_SEARCH_NODES = 512
        private val SNAPSHOT_IDS = AtomicLong(0)

        internal val SCROLL_ACTION_IDS: Set<Int> = setOf(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_UP.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_DOWN.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT.id,
        ).let { actions ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                actions + AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_IN_DIRECTION.id
            } else {
                actions
            }
        }
    }
}

fun AccessibilityNodeInfo.boundsInScreenRect(): Rect =
    Rect().also { getBoundsInScreen(it) }

fun AccessibilityNodeInfo.realText(): String =
    if (isShowingHintText) "" else text?.toString().orEmpty()

fun AccessibilityNodeInfo.supportedActionIds(): Set<Int> =
    actionList.mapTo(hashSetOf()) { action -> action.id }

fun AccessibilityNodeInfo.hasScrollCapability(): Boolean =
    isScrollable || AccessibilityNodeTreeCollector.SCROLL_ACTION_IDS.any(supportedActionIds()::contains)
