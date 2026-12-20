package io.github.mangi.nexo.agent.accessibility

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mangi.nexo.agent.device.RootScrollMotionContract
import io.github.mangi.nexo.agent.device.ScrollAmount
import io.github.mangi.nexo.agent.device.ScrollAxis
import io.github.mangi.nexo.agent.device.ScrollAxisContract
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.mangi.nexo.agent.device.ScrollEvidence
import io.github.mangi.nexo.agent.device.ScrollEvidenceContract
import io.github.mangi.nexo.agent.device.ScrollMovementSource
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Scroll execution, scroll-event observation gate, boundary detection, and content-anchor
 * displacement inference for accessibility actions.
 */
class AccessibilityScrollEngine(
    private val service: AccessibilityNodeHost,
    private val nodeCollector: AccessibilityNodeTreeCollector,
    private val actionExecutor: AccessibilityActionExecutor,
) {
    private val scrollEventLock = ReentrantLock()
    private val scrollEventArrived = scrollEventLock.newCondition()
    private val scrollActionLock = ReentrantLock()
    private val recentScrollSignals = ArrayDeque<ScrollSignal>()
    private val scrollEventObservationGate = ScrollEventObservationGate(uptimeMillis = SystemClock::uptimeMillis)
    private val scrollEventExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(SCROLL_EVENT_QUEUE_CAPACITY),
        { runnable -> Thread(runnable, "agent-scroll-event").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    fun clearState() {
        scrollEventObservationGate.clear()
        scrollEventLock.lock()
        try {
            recentScrollSignals.clear()
            scrollEventArrived.signalAll()
        } finally { scrollEventLock.unlock() }
    }

    fun shutdown() {
        scrollEventExecutor.shutdownNow()
    }

    fun observeScrollEvent(event: AccessibilityEvent) {
        scrollEventObservationGate.withMatchingObservation(
            event.packageName?.toString().orEmpty(), event.windowId, event.eventTime,
        ) { observation ->
            val eventCopy = try {
                AccessibilityEvent(event)
            } catch (error: RuntimeException) {
                AndroidAgentLogger.warnThrottled("scroll_event_copy") {
                    "Agent accessibility action=observe_scroll_event outcome=copy_failed error=${error.javaClass.simpleName}"
                }
                return@withMatchingObservation
            }
            scrollEventExecutor.execute {
                if (!scrollEventObservationGate.isActive(observation)) return@execute
                val signal = resolveScrollSignal(eventCopy) ?: return@execute
                recordScrollSignal(observation, signal)
            }
        }
    }

    fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        guard: AccessibilityDispatchGuard,
    ): ScrollActionResult {
        val validation = service.runOnMainSync { nodeCollector.validateNode(snapshot, index) }
            ?: return ScrollActionResult.failure(direction, "SERVICE_TIMEOUT", "无障碍服务主线程无响应", targetIndex = index)
        val validationNode = when (validation) {
            is AccessibilityNodeValidation.Invalid -> return ScrollActionResult.failure(
                direction, validation.result.code, validation.result.message, targetIndex = index,
            )
            is AccessibilityNodeValidation.Valid -> validation.indexedNode
        }
        val scrollable = validationNode.scrollTarget?.resolveFor(validationNode.node)
        if (validationNode.scrollTarget != null && scrollable == null) {
            return ScrollActionResult.failure(direction, "STALE_ACTION_TARGET", "节点的滚动容器已经变化，请重新观察屏幕", targetIndex = index)
        }
        scrollable ?: return ScrollActionResult.failure(direction, "NOT_SCROLLABLE", "指定节点及其父节点不可滚动", targetIndex = index)
        return scrollNested(scrollable, direction, index, amount, snapshot.displayId, guard)
    }

    fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        displayId: Int = Display.DEFAULT_DISPLAY,
        guard: AccessibilityDispatchGuard,
    ): ScrollActionResult {
        val target = service.runOnMainSync {
            nodeCollector.activeRootOnDisplay(displayId)?.let { findBestScrollableNode(it, direction, displayId) }
        } ?: return ScrollActionResult.failure(direction, "NO_ACTIVE_WINDOW", "当前活动窗口不可访问")
        return scrollNested(target, direction, null, amount, displayId, guard)
    }

    private fun scrollNested(
        target: AccessibilityNodeInfo, direction: ScrollDirection, index: Int?, amount: ScrollAmount,
        displayId: Int, guard: AccessibilityDispatchGuard,
    ): ScrollActionResult {
        val result = executeScroll(target, direction, index, amount, displayId, guard)
        if (!result.canBubbleScroll()) return result
        val ancestor = service.runOnMainSync {
            if (!target.refresh()) null else findScrollableAncestor(target, direction, displayId)
        } ?: return result
        return executeScroll(ancestor, direction, index, amount, displayId, guard)
    }

    private fun executeScroll(
        target: AccessibilityNodeInfo,
        direction: ScrollDirection,
        targetIndex: Int?,
        amount: ScrollAmount,
        displayId: Int,
        guard: AccessibilityDispatchGuard,
    ): ScrollActionResult = scrollActionLock.withLock {
        val startedAt = SystemClock.elapsedRealtime()
        if (service.runOnMainSync { target.refresh() } != true || !target.isVisibleToUser || !target.isEnabled) {
            return ScrollActionResult.failure(direction, "STALE_NODE", "滚动目标已经失效，请重新观察屏幕", targetIndex = targetIndex)
        }
        if (target.exposesOnlyOppositeAxis(direction)) {
            return ScrollActionResult.failure(
                direction, "AXIS_MISMATCH", "目标只支持另一滚动轴；为避免误触侧滑，本次未执行任何动作",
                targetIndex = targetIndex, elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            )
        }
        val packageName = target.packageName?.toString().orEmpty()
        val windowId = target.windowId
        val beforeAnchors = scrollContentAnchors(target)
        val targetIdentity = ScrollTargetIdentity.from(target)
        val method = if (amount == ScrollAmount.PAGE) chooseScrollMethod(target, direction) else null
        var methodName = method?.name.orEmpty()
        return withScrollEventObservation(packageName, windowId) { observation ->
            val nodeDispatch = method?.let { selected ->
                actionExecutor.performNodeAction(target, selected.actionId, selected.args, guard, displayId)
            }
            if (nodeDispatch == ActionDispatch.LEASE_EXPIRED) {
                return ScrollActionResult.failure(
                    direction, "DISPLAY_LEASE_EXPIRED", "虚拟屏操作所属会话已变化；本次滚动未发送，请重新观察后再操作。",
                    targetIndex = targetIndex, elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                )
            }
            if (nodeDispatch == ActionDispatch.OUTCOME_UNKNOWN) {
                return ScrollActionResult.failure(
                    direction, "ACTION_OUTCOME_UNKNOWN", "滚动动作可能已提交，但系统未在时限内返回结果；请先重新观察，避免重复滚动",
                    method = methodName, targetIndex = targetIndex, elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                )
            }
            var accepted = nodeDispatch == ActionDispatch.ACCEPTED
            if (!accepted) {
                if (service.runOnMainSync { target.refresh() && isAtScrollBoundary(target, direction) } == true) {
                    return ScrollActionResult.boundary(direction, methodName, targetIndex, SystemClock.elapsedRealtime() - startedAt)
                }
                val gesture = direction.gestureWithin(nodeCollector.clippedNodeBounds(target, displayId), amount)
                    ?: return ScrollActionResult.failure(direction, "INVALID_NODE_BOUNDS", "滚动目标没有足够的可用区域", targetIndex = targetIndex)
                methodName = "GESTURE_SWIPE"
                val gestureResult = actionExecutor.gestureSwipe(
                    gesture.start.x.toFloat(), gesture.start.y.toFloat(), gesture.end.x.toFloat(), gesture.end.y.toFloat(),
                    SCROLL_GESTURE_DURATION_MS, displayId = displayId, guard = guard,
                )
                if (!gestureResult.ok) {
                    return ScrollActionResult.failure(
                        direction, gestureResult.code, gestureResult.message, methodName, targetIndex, elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    )
                }
                accepted = true
            }
            if (!accepted) {
                if (service.runOnMainSync { target.refresh() && isAtScrollBoundary(target, direction) } == true) {
                    return ScrollActionResult.boundary(direction, methodName, targetIndex, SystemClock.elapsedRealtime() - startedAt)
                }
                return ScrollActionResult.failure(
                    direction, "ACTION_FAILED", "系统拒绝滚动动作", methodName, targetIndex, elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                )
            }
            val signal = awaitScrollSignal(observation, targetIdentity, SCROLL_VERIFY_TIMEOUT_MS)
            val afterAnchors = service.runOnMainSync { if (target.refresh()) scrollContentAnchors(target) else emptyList() }.orEmpty()
            val eventDelta = signal?.axisDelta(direction.axis)?.takeIf { it != 0 }
            val anchorDelta = inferScrollAnchorDelta(beforeAnchors, afterAnchors, direction)
            val delta = eventDelta ?: anchorDelta
            val movementSource = when { eventDelta != null -> ScrollMovementSource.EVENT; anchorDelta != null -> ScrollMovementSource.ANCHOR_MOTION; else -> null }
            val boundary = service.runOnMainSync { target.refresh() && isAtScrollBoundary(target, direction, signal) } == true
            val evidence = ScrollEvidenceContract.classify(direction, delta, movementSource, boundary)
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val dx = delta.takeIf { direction.axis == ScrollAxis.HORIZONTAL }
            val dy = delta.takeIf { direction.axis == ScrollAxis.VERTICAL }
            when (evidence) {
                ScrollEvidence.DIRECTION_MISMATCH -> ScrollActionResult.failure(
                    direction, "DIRECTION_MISMATCH", "界面向请求方向的反方向移动", methodName, targetIndex, dx, dy, elapsedMs,
                )
                ScrollEvidence.MOVED_BY_EVENT, ScrollEvidence.MOVED_BY_ANCHOR_MOTION -> ScrollActionResult(
                    ok = true, direction = direction, moved = true, atBoundary = boundary, method = methodName,
                    deltaX = dx, deltaY = dy, verifiedBy = if (evidence == ScrollEvidence.MOVED_BY_EVENT) "scroll_event" else "anchor_motion",
                    elapsedMs = elapsedMs, targetIndex = targetIndex,
                )
                ScrollEvidence.AT_BOUNDARY -> ScrollActionResult.boundary(direction, methodName, targetIndex, elapsedMs)
                else -> ScrollActionResult.failure(
                    direction, "ACTION_OUTCOME_UNKNOWN", "滚动动作已经发出，但无法确认内容位移；请先重新观察，禁止直接重试",
                    methodName, targetIndex, dx, dy, elapsedMs,
                )
            }
        }
    }

    private inline fun <T> withScrollEventObservation(packageName: String, windowId: Int, block: (ScrollEventObservationGate.Observation) -> T): T {
        val observation = scrollEventObservationGate.begin(packageName, windowId, SCROLL_EVENT_OBSERVATION_TIMEOUT_MS)
        return try { block(observation) } finally { scrollEventObservationGate.end(observation) }
    }

    private fun resolveScrollSignal(event: AccessibilityEvent): ScrollSignal? {
        val source = try {
            event.getSource(0)
        } catch (error: RuntimeException) {
            AndroidAgentLogger.warnThrottled("scroll_event_source") {
                "Agent accessibility action=resolve_scroll_event outcome=source_failed error=${error.javaClass.simpleName}"
            }
            null
        } ?: return null
        return ScrollSignal(
            0L, event.packageName?.toString().orEmpty(), event.windowId, event.scrollDeltaX, event.scrollDeltaY,
            event.scrollX, event.scrollY, event.maxScrollX, event.maxScrollY, event.fromIndex, event.toIndex,
            source.uniqueId.orEmpty(), source.viewIdResourceName.orEmpty(), source.className?.toString().orEmpty(), source.boundsInScreenRect(),
        )
    }

    private fun recordScrollSignal(observation: ScrollEventObservationGate.Observation, signal: ScrollSignal) {
        scrollEventLock.lock()
        try {
            if (!scrollEventObservationGate.isActive(observation)) return
            recentScrollSignals.addLast(signal.copy(observationToken = observation.token))
            while (recentScrollSignals.size > MAX_SCROLL_SIGNALS) recentScrollSignals.removeFirst()
            scrollEventArrived.signalAll()
        } finally { scrollEventLock.unlock() }
    }

    private fun awaitScrollSignal(
        observation: ScrollEventObservationGate.Observation,
        targetIdentity: ScrollTargetIdentity,
        timeoutMillis: Long,
    ): ScrollSignal? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        scrollEventLock.lock()
        try {
            while (true) {
                if (!scrollEventObservationGate.isActive(observation)) return null
                val signal = recentScrollSignals.firstOrNull { c ->
                    observation.matches(c.observationToken, c.packageName, c.windowId) && c.matchesTarget(targetIdentity)
                }
                if (signal != null) return signal
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) return null
                try { scrollEventArrived.await(remaining, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt(); return null
                }
            }
        } finally { scrollEventLock.unlock() }
    }

    fun findBestScrollableNode(root: AccessibilityNodeInfo, direction: ScrollDirection, displayId: Int = Display.DEFAULT_DISPLAY): AccessibilityNodeInfo {
        val candidates = mutableListOf<ScrollCandidate>()
        val activePath = hashSetOf<AccessibilityNodeInfo>()
        var visitedNodes = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > AccessibilityNodeTreeCollector.MAX_UI_TREE_DEPTH || visitedNodes >= MAX_SCROLL_SEARCH_NODES || !activePath.add(node)) return
            visitedNodes++
            try {
                if (!node.isVisibleToUser) return
                if (node.isEnabled && node.hasScrollCapability()) {
                    val bounds = nodeCollector.clippedNodeBounds(node, displayId)
                    if (!node.exposesOnlyOppositeAxis(direction) && !bounds.isEmpty && direction.gestureWithin(bounds) != null) {
                        candidates += ScrollCandidate(node, node.directionSupportRank(direction), depth, bounds.width().toLong() * bounds.height().toLong())
                    }
                }
                for (i in 0 until node.childCount) {
                    runCatching { node.getChild(i) }.getOrNull()?.let { visit(it, depth + 1) }
                }
            } finally { activePath.remove(node) }
        }
        visit(root, 0)
        return candidates.maxWithOrNull(compareBy<ScrollCandidate> { it.supportRank > 0 }
            .thenBy { it.depth }.thenBy { it.supportRank }.thenBy { it.area })?.node ?: root
    }

    private fun findScrollableAncestor(
        descendant: AccessibilityNodeInfo,
        direction: ScrollDirection,
        displayId: Int,
    ): AccessibilityNodeInfo? {
        val packageName = descendant.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val windowId = descendant.windowId
        var parent = runCatching { descendant.parent }.getOrNull()
        var depth = 0
        while (parent != null && depth++ <= AccessibilityNodeTreeCollector.MAX_UI_TREE_DEPTH) {
            val candidate = parent
            if (candidate.packageName?.toString() != packageName || candidate.windowId != windowId ||
                candidate == descendant) return null
            if (candidate.isVisibleToUser && candidate.isEnabled && candidate.hasScrollCapability() &&
                !candidate.exposesOnlyOppositeAxis(direction) &&
                !nodeCollector.clippedNodeBounds(candidate, displayId).isEmpty
            ) return candidate
            parent = runCatching { candidate.parent }.getOrNull()
        }
        return null
    }

    private fun AccessibilityNodeInfo.directionSupportRank(direction: ScrollDirection): Int {
        val actions = supportedActionIds()
        val hasV = VERTICAL_DIRECTION_ACTION_IDS.any(actions::contains)
        val hasH = HORIZONTAL_DIRECTION_ACTION_IDS.any(actions::contains)
        return when {
            direction.exactScrollActionId() in actions -> 4
            direction.pageActionId() in actions -> 3
            ScrollAxisContract.mayTreatLegacyActionsAsVertical(direction.axis, hasV, hasH) &&
                (AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actions || AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actions) -> 2
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_IN_DIRECTION.id in actions -> 1
            else -> 0
        }
    }

    private fun AccessibilityNodeInfo.exposesOnlyOppositeAxis(direction: ScrollDirection): Boolean {
        val actions = supportedActionIds()
        return ScrollAxisContract.exposesOnlyOppositeAxis(direction.axis, VERTICAL_DIRECTION_ACTION_IDS.any(actions::contains), HORIZONTAL_DIRECTION_ACTION_IDS.any(actions::contains))
    }

    private fun chooseScrollMethod(node: AccessibilityNodeInfo, direction: ScrollDirection): ScrollMethod? {
        if (node.exposesOnlyOppositeAxis(direction)) return null
        val actionIds = node.supportedActionIds()
        val hasV = VERTICAL_DIRECTION_ACTION_IDS.any(actionIds::contains)
        val hasH = HORIZONTAL_DIRECTION_ACTION_IDS.any(actionIds::contains)
        val exact = direction.exactScrollActionId()
        if (exact in actionIds) return ScrollMethod(exact, "ACTION_SCROLL_${direction.name}")
        val page = direction.pageActionId()
        if (page in actionIds) return ScrollMethod(page, "ACTION_PAGE_${direction.name}")
        if (ScrollAxisContract.mayTreatLegacyActionsAsVertical(direction.axis, hasV, hasH)) {
            val fallback = if (direction == ScrollDirection.DOWN) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (fallback in actionIds) return ScrollMethod(fallback, if (direction == ScrollDirection.DOWN) "ACTION_SCROLL_FORWARD" else "ACTION_SCROLL_BACKWARD")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val inDir = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_IN_DIRECTION.id
            if (inDir in actionIds) {
                return ScrollMethod(inDir, "ACTION_SCROLL_IN_DIRECTION", Bundle().apply { putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_DIRECTION_INT, direction.focusDirection()) })
            }
        }
        return null
    }

    private fun isAtScrollBoundary(node: AccessibilityNodeInfo, direction: ScrollDirection, signal: ScrollSignal? = null): Boolean {
        if (signal != null && signal.axisDelta(direction.axis) != null) {
            when (direction) {
                ScrollDirection.UP -> if (signal.maxScrollY > 0 && signal.scrollY <= 0) return true
                ScrollDirection.DOWN -> if (signal.maxScrollY > 0 && signal.scrollY >= signal.maxScrollY) return true
                ScrollDirection.LEFT -> if (signal.maxScrollX > 0 && signal.scrollX <= 0) return true
                ScrollDirection.RIGHT -> if (signal.maxScrollX > 0 && signal.scrollX >= signal.maxScrollX) return true
            }
        }
        if (chooseScrollMethod(node, direction) != null) return false
        return chooseScrollMethod(node, direction.opposite()) != null
    }

    private fun scrollContentAnchors(root: AccessibilityNodeInfo): List<ScrollAnchor> {
        val anchors = ArrayList<ScrollAnchor>(SCROLL_ANCHOR_NODE_LIMIT)
        val activePath = hashSetOf<AccessibilityNodeInfo>()
        val rootBounds = root.boundsInScreenRect()
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > AccessibilityNodeTreeCollector.MAX_UI_TREE_DEPTH || anchors.size >= SCROLL_ANCHOR_NODE_LIMIT || !activePath.add(node)) return
            try {
                if (!node.isVisibleToUser) return
                val bounds = node.boundsInScreenRect()
                if (node.uniqueId?.isNotBlank() == true || node.viewIdResourceName?.isNotBlank() == true ||
                    node.text?.isNotBlank() == true || node.contentDescription?.isNotBlank() == true
                ) {
                    val key = "${node.uniqueId.orEmpty()}|${node.className?.toString().orEmpty()}|${node.viewIdResourceName.orEmpty()}|" +
                        "${node.text?.toString().orEmpty().take(80)}|${node.contentDescription?.toString().orEmpty().take(80)}"
                    anchors += ScrollAnchor(key, bounds.centerX() - rootBounds.left, bounds.centerY() - rootBounds.top)
                }
                for (i in 0 until node.childCount) {
                    runCatching { node.getChild(i) }.getOrNull()?.let { visit(it, depth + 1) }
                }
            } finally { activePath.remove(node) }
        }
        visit(root, 0)
        return anchors
    }

    private fun inferScrollAnchorDelta(before: List<ScrollAnchor>, after: List<ScrollAnchor>, direction: ScrollDirection): Int? {
        fun unique(list: List<ScrollAnchor>) = list.groupBy(ScrollAnchor::key).mapNotNull { (k, m) -> m.singleOrNull()?.let { k to it } }.toMap()
        val afterMap = unique(after)
        val deltas = unique(before).mapNotNull { (k, old) ->
            val next = afterMap[k] ?: return@mapNotNull null
            if (direction.axis == ScrollAxis.VERTICAL) next.centerY - old.centerY else next.centerX - old.centerX
        }
        return RootScrollMotionContract.inferScrollDelta(deltas)
    }

    private fun ScrollDirection.exactScrollActionId(): Int = when (this) {
        ScrollDirection.UP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        ScrollDirection.DOWN -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        ScrollDirection.LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
        ScrollDirection.RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
    }

    private fun ScrollDirection.pageActionId(): Int = when (this) {
        ScrollDirection.UP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_UP.id
        ScrollDirection.DOWN -> AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_DOWN.id
        ScrollDirection.LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT.id
        ScrollDirection.RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT.id
    }

    private fun ScrollDirection.focusDirection(): Int = when (this) {
        ScrollDirection.UP -> View.FOCUS_UP; ScrollDirection.DOWN -> View.FOCUS_DOWN
        ScrollDirection.LEFT -> View.FOCUS_LEFT; ScrollDirection.RIGHT -> View.FOCUS_RIGHT
    }

    private fun ScrollDirection.opposite(): ScrollDirection = when (this) {
        ScrollDirection.UP -> ScrollDirection.DOWN; ScrollDirection.DOWN -> ScrollDirection.UP
        ScrollDirection.LEFT -> ScrollDirection.RIGHT; ScrollDirection.RIGHT -> ScrollDirection.LEFT
    }

    private data class ScrollCandidate(val node: AccessibilityNodeInfo, val supportRank: Int, val depth: Int, val area: Long)
    private data class ScrollAnchor(val key: String, val centerX: Int, val centerY: Int)
    private data class ScrollMethod(val actionId: Int, val name: String, val args: Bundle? = null)

    private data class ScrollSignal(
        val observationToken: Long, val packageName: String, val windowId: Int, val deltaX: Int, val deltaY: Int,
        val scrollX: Int, val scrollY: Int, val maxScrollX: Int, val maxScrollY: Int, val fromIndex: Int, val toIndex: Int,
        val sourceUniqueId: String, val sourceViewId: String, val sourceClassName: String, val sourceBounds: Rect,
    ) {
        fun axisDelta(axis: ScrollAxis): Int? = ScrollEvidenceContract.normalizeAccessibilityDelta(if (axis == ScrollAxis.HORIZONTAL) deltaX else deltaY)

        fun matchesTarget(target: ScrollTargetIdentity): Boolean {
            if (target.uniqueId.isNotBlank() && sourceUniqueId.isNotBlank()) return target.uniqueId == sourceUniqueId
            if (target.viewId.isNotBlank() && sourceViewId.isNotBlank()) return target.viewId == sourceViewId && target.className == sourceClassName
            return target.className == sourceClassName && target.bounds == sourceBounds
        }
    }

    private data class ScrollTargetIdentity(val uniqueId: String, val viewId: String, val className: String, val bounds: Rect) {
        companion object {
            fun from(node: AccessibilityNodeInfo) = ScrollTargetIdentity(
                node.uniqueId.orEmpty(), node.viewIdResourceName.orEmpty(), node.className?.toString().orEmpty(), node.boundsInScreenRect(),
            )
        }
    }

    private companion object {
        const val MAX_SCROLL_SEARCH_NODES = 512
        const val SCROLL_ANCHOR_NODE_LIMIT = 48
        const val SCROLL_GESTURE_DURATION_MS = 300L
        const val SCROLL_VERIFY_TIMEOUT_MS = 520L
        const val SCROLL_EVENT_OBSERVATION_TIMEOUT_MS = 3_000L + SCROLL_GESTURE_DURATION_MS + 1_500L + SCROLL_VERIFY_TIMEOUT_MS
        const val SCROLL_EVENT_QUEUE_CAPACITY = 1
        const val MAX_SCROLL_SIGNALS = 64

        val VERTICAL_DIRECTION_ACTION_IDS = setOf(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_UP.id, AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_DOWN.id,
        )
        val HORIZONTAL_DIRECTION_ACTION_IDS = setOf(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_LEFT.id, AccessibilityNodeInfo.AccessibilityAction.ACTION_PAGE_RIGHT.id,
        )
    }
}

internal fun ScrollActionResult.canBubbleScroll(): Boolean =
    !moved && (code == "AXIS_MISMATCH" || ok && code.isEmpty() && atBoundary == true)
