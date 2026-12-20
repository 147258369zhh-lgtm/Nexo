package io.github.mangi.nexo.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** The host validates display ownership and keeps it locked during each actual dispatch. */
fun interface AccessibilityDispatchGuard {
    fun dispatch(displayId: Int, action: () -> Unit): Boolean
}

internal enum class ActionDispatch {
    ACCEPTED,
    REJECTED,
    LEASE_EXPIRED,
    OUTCOME_UNKNOWN;

    companion object {
        fun fromAccepted(accepted: Boolean) = if (accepted) ACCEPTED else REJECTED
    }
}

/**
 * Node action, text input, clipboard, global action, and gesture dispatcher
 * using a host-supplied display guard at dispatch time.
 */
class AccessibilityActionExecutor(
    private val service: AccessibilityService,
    private val nodeCollector: AccessibilityNodeTreeCollector,
    private val mainThread: AccessibilityMainThread,
) {
    private enum class GestureDispatch {
        COMPLETED,
        CANCELLED,
        NOT_DISPATCHED,
        STALE_LEASE,
        OUTCOME_UNKNOWN,
        TARGET_CHANGED,
    }

    fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        guard: AccessibilityDispatchGuard,
    ): NodeActionResult = withValidatedClickNode(snapshot, index) { indexed ->
        val node = indexed.node
        val actionable = indexed.clickTarget?.resolveFor(node)
        if (indexed.clickTarget != null && actionable == null) {
            NodeActionResult.failure("STALE_ACTION_TARGET", "节点的可点击目标已经变化，请重新观察屏幕")
        } else if (actionable != null) {
            val safeExpand = nodeCollector.run { indexed.isSafeExpandTarget() }
            when (performNodeAction(
                actionable, AccessibilityNodeInfo.ACTION_CLICK, guard = guard,
                displayId = snapshot.displayId,
            )) {
                ActionDispatch.ACCEPTED -> {
                    val accepted = NodeActionResult.success(method = "ACTION_CLICK")
                    if (!safeExpand || Looper.myLooper() == Looper.getMainLooper()) return@withValidatedClickNode accepted
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@withValidatedClickNode accepted
                    }
                    val bounds = nodeCollector.clippedNodeBounds(node, snapshot.displayId)
                    if (bounds.isEmpty || bounds != indexed.bounds) return@withValidatedClickNode accepted
                    dispatchGestureResult(
                        path = Path().apply {
                            moveTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                            lineTo(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                        },
                        durationMs = 50L, successMethod = "GESTURE_TAP",
                        displayId = snapshot.displayId, guard = guard,
                        beforeDispatch = { nodeCollector.unchangedExpandTarget(snapshot, indexed) },
                    ).let { if (it.code == "GESTURE_TARGET_CHANGED") accepted else it }
                }
                ActionDispatch.REJECTED -> {
                    val bounds = nodeCollector.clippedNodeBounds(node, snapshot.displayId)
                    if (!bounds.isEmpty) {
                        gestureTap(
                            bounds.centerX().toFloat(), bounds.centerY().toFloat(),
                            displayId = snapshot.displayId, guard = guard,
                        )
                    } else {
                        NodeActionResult.failure("ACTION_FAILED", "目标节点拒绝点击动作")
                    }
                }
                ActionDispatch.LEASE_EXPIRED -> displayLeaseExpiredAction()
                ActionDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
            }
        } else {
            val bounds = nodeCollector.clippedNodeBounds(node, snapshot.displayId)
            if (bounds.isEmpty) {
                NodeActionResult.failure("INVALID_NODE_BOUNDS", "目标节点没有可点击区域")
            } else {
                gestureTap(
                    bounds.centerX().toFloat(), bounds.centerY().toFloat(),
                    displayId = snapshot.displayId, guard = guard,
                )
            }
        }
    }

    fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        guard: AccessibilityDispatchGuard,
    ): NodeActionResult = withValidatedIndexedNode(snapshot, index) { indexed ->
        val node = indexed.node
        val actionable = indexed.longClickTarget?.resolveFor(node)
        if (indexed.longClickTarget != null && actionable == null) {
            NodeActionResult.failure("STALE_ACTION_TARGET", "节点的可长按目标已经变化，请重新观察屏幕")
        } else if (actionable != null) {
            when (performNodeAction(
                actionable, AccessibilityNodeInfo.ACTION_LONG_CLICK, guard = guard,
                displayId = snapshot.displayId,
            )) {
                ActionDispatch.ACCEPTED -> NodeActionResult.success(method = "ACTION_LONG_CLICK")
                ActionDispatch.REJECTED -> NodeActionResult.failure("ACTION_FAILED", "目标节点拒绝长按动作")
                ActionDispatch.LEASE_EXPIRED -> displayLeaseExpiredAction()
                ActionDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
            }
        } else {
            val bounds = nodeCollector.clippedNodeBounds(node, snapshot.displayId)
            if (bounds.isEmpty) {
                NodeActionResult.failure("INVALID_NODE_BOUNDS", "目标节点没有可长按区域")
            } else {
                gestureTap(
                    bounds.centerX().toFloat(), bounds.centerY().toFloat(),
                    durationMs = durationMs.coerceIn(300L, 3_000L),
                    displayId = snapshot.displayId, guard = guard,
                ).let { result -> if (result.ok) result.copy(method = "GESTURE_LONG_PRESS") else result }
            }
        }
    }

    fun inputTextFocused(
        text: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): NodeActionResult = mainThread.runNodeActionOnMainSync {
        val node = findFocusedEditableNode(displayId)
            ?: return@runNodeActionOnMainSync NodeActionResult.failure(
                "NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点",
            )
        node.incrementalTextValidationError()?.let { return@runNodeActionOnMainSync it }
        val plan = TextEditPlanner.insertAtSelection(
            currentText = node.realText(),
            insertedText = text,
            selectionStart = node.textSelectionStart,
            selectionEnd = node.textSelectionEnd,
        ) ?: return@runNodeActionOnMainSync NodeActionResult.failure(
            "TEXT_SELECTION_UNAVAILABLE", "当前输入框未提供可靠光标或选区；请用 replace_text 提供完整值",
        )
        setNodeText(node, plan.text, plan.cursor)
    }

    fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): NodeActionResult {
        if (index != null) {
            val requiredSnapshot = snapshot
                ?: return NodeActionResult.failure("NO_OBSERVATION", "指定 index 需要有效观察快照")
            // Validate and mutate in the same main-thread task. The caller already holds
            // any required display lease while awaiting this result.
            return mainThread.runNodeActionOnMainSync {
                val validation = nodeCollector.validateNode(requiredSnapshot, index)
                val node = when (validation) {
                    is AccessibilityNodeValidation.Invalid -> return@runNodeActionOnMainSync validation.result
                    is AccessibilityNodeValidation.Valid -> validation.indexedNode.node
                }
                if (!node.isEditable) NodeActionResult.failure("NOT_EDITABLE", "指定节点不可编辑")
                else setNodeText(node, text, text.length)
            }
        }
        return mainThread.runNodeActionOnMainSync {
            val node = findFocusedEditableNode(snapshot?.displayId ?: displayId)
                ?: return@runNodeActionOnMainSync NodeActionResult.failure(
                    "NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点",
                )
            setNodeText(node, text, text.length)
        }
    }

    fun pasteText(
        text: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): NodeActionResult = mainThread.runNodeActionOnMainSync {
        val node = findFocusedEditableNode(displayId)
            ?: return@runNodeActionOnMainSync NodeActionResult.failure(
                "NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点",
            )
        node.incrementalTextValidationError()?.let { return@runNodeActionOnMainSync it }
        val plan = TextEditPlanner.insertAtSelection(
            currentText = node.realText(),
            insertedText = text,
            selectionStart = node.textSelectionStart,
            selectionEnd = node.textSelectionEnd,
        ) ?: return@runNodeActionOnMainSync NodeActionResult.failure(
            "TEXT_SELECTION_UNAVAILABLE", "当前输入框未提供可靠光标或选区；请用 replace_text 提供完整值",
        )
        val directResult = setNodeText(node, plan.text, plan.cursor)
        if (directResult.ok) return@runNodeActionOnMainSync directResult.copy(method = "ACTION_SET_TEXT_PASTE")
        if (directResult.code != "ACTION_FAILED") return@runNodeActionOnMainSync directResult
        pasteClipboardOnNode(node, text, plan.text)
    }

    fun imeEnter(displayId: Int = Display.DEFAULT_DISPLAY): NodeActionResult =
        mainThread.runNodeActionOnMainSync {
            val node = findFocusedEditableNode(displayId)
                ?: return@runNodeActionOnMainSync NodeActionResult.failure(
                    "NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点",
                )
            if (node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                NodeActionResult.success(method = "ACTION_IME_ENTER")
            } else {
                NodeActionResult.failure("ACTION_FAILED", "输入节点拒绝回车动作")
            }
        }

    fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long = 50L,
        displayId: Int = Display.DEFAULT_DISPLAY,
        guard: AccessibilityDispatchGuard,
    ): NodeActionResult = dispatchGestureResult(
        path = Path().apply { moveTo(x, y); lineTo(x, y) },
        durationMs = durationMs.coerceIn(1L, 3_000L),
        successMethod = "GESTURE_TAP",
        displayId = displayId,
        guard = guard,
    )

    fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int = Display.DEFAULT_DISPLAY,
        guard: AccessibilityDispatchGuard,
    ): NodeActionResult = dispatchGestureResult(
        path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) },
        durationMs = durationMs.coerceIn(100L, 3_000L),
        successMethod = "GESTURE_SWIPE",
        displayId = displayId,
        guard = guard,
    )

    fun globalActionResult(name: String): NodeActionResult {
        val action = when (name.uppercase()) {
            "BACK" -> AccessibilityService.GLOBAL_ACTION_BACK
            "HOME" -> AccessibilityService.GLOBAL_ACTION_HOME
            "RECENTS" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> return NodeActionResult.failure("INVALID_ARGUMENT", "不支持的系统动作")
        }
        return mainThread.runNodeActionOnMainSync {
            if (service.performGlobalAction(action)) {
                NodeActionResult.success(method = "GLOBAL_ACTION_${name.uppercase()}")
            } else {
                NodeActionResult.failure("ACTION_FAILED", "系统拒绝全局动作")
            }
        }
    }

    fun copyToClipboard(text: String): NodeActionResult =
        mainThread.runNodeActionOnMainSync {
            val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            NodeActionResult.success(method = "CLIPBOARD_SET")
        }

    fun readClipboard(): ClipboardReadResult = mainThread.runOnMainSync {
        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = runCatching { clipboard.primaryClip }.getOrNull()
            ?: return@runOnMainSync ClipboardReadResult.failure()
        if (clip.itemCount <= 0) return@runOnMainSync ClipboardReadResult.failure()
        ClipboardReadResult(
            ok = true,
            text = clip.getItemAt(0).coerceToText(service)?.toString().orEmpty(),
        )
    } ?: ClipboardReadResult.failure(code = "SERVICE_TIMEOUT")

    internal fun performNodeAction(
        node: AccessibilityNodeInfo,
        action: Int,
        args: Bundle? = null,
        guard: AccessibilityDispatchGuard,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): ActionDispatch {
        var accepted = false
        val invoke = { accepted = if (args == null) node.performAction(action) else node.performAction(action, args) }
        val result = mainThread.callOnMainSync {
            if (guard.dispatch(displayId, invoke)) ActionDispatch.fromAccepted(accepted)
            else ActionDispatch.LEASE_EXPIRED
        }
        return when (result) {
            is AccessibilityMainThread.MainThreadCallResult.Completed -> result.value ?: ActionDispatch.REJECTED
            AccessibilityMainThread.MainThreadCallResult.NOT_STARTED -> ActionDispatch.REJECTED
            AccessibilityMainThread.MainThreadCallResult.OUTCOME_UNKNOWN -> ActionDispatch.OUTCOME_UNKNOWN
        }
    }

    private fun withValidatedIndexedNode(
        snapshot: NodeSnapshot,
        index: Int,
        block: (IndexedNode) -> NodeActionResult,
    ): NodeActionResult {
        val validation = mainThread.runOnMainSync { nodeCollector.validateNode(snapshot, index) }
            ?: return NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍服务主线程无响应")
        return when (validation) {
            is AccessibilityNodeValidation.Invalid -> validation.result
            is AccessibilityNodeValidation.Valid -> block(validation.indexedNode)
        }
    }

    private fun withValidatedClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        block: (IndexedNode) -> NodeActionResult,
    ): NodeActionResult {
        val validation = mainThread.runOnMainSync {
            val result = nodeCollector.validateNode(snapshot, index)
            if (result is AccessibilityNodeValidation.Invalid &&
                result.result.code in setOf("STALE_NODE", "STALE_CONTENT", "IDENTITY_CHANGED")) {
                nodeCollector.relocateClickNode(snapshot, index)?.let { AccessibilityNodeValidation.Valid(it) } ?: result
            } else result
        } ?: return NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍服务主线程无响应")
        return when (validation) {
            is AccessibilityNodeValidation.Invalid -> validation.result
            is AccessibilityNodeValidation.Valid -> block(validation.indexedNode)
        }
    }

    private fun setNodeText(
        node: AccessibilityNodeInfo,
        text: String,
        cursor: Int,
    ): NodeActionResult {
        if (!node.isFocused) runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val setTextArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var dispatched = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)
        if (!dispatched) {
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            SystemClock.sleep(50L)
            dispatched = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)
        }
        if (!dispatched) {
            if (text.isNotEmpty() && !node.isPassword && node.realText().isEmpty()) {
                val pasteFallback = pasteClipboardOnNode(node, text, text)
                if (pasteFallback.ok || pasteFallback.code == "ACTION_OUTCOME_UNKNOWN") return pasteFallback
            }
            return NodeActionResult.failure("ACTION_FAILED", "输入节点拒绝文本修改动作")
        }
        val safeCursor = cursor.coerceIn(0, text.length)
        val selectionArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, safeCursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, safeCursor)
        }
        var refreshed = runCatching { node.refresh() }.getOrDefault(false)
        if (!node.isPassword && (!refreshed || node.realText() != text)) {
            SystemClock.sleep(80L)
            refreshed = runCatching { node.refresh() }.getOrDefault(false)
        }
        if (!node.isPassword && (!refreshed || node.realText() != text)) {
            return NodeActionResult.outcomeUnknown()
        }
        val selectionRestored = refreshed && node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
        return NodeActionResult.success(
            method = if (selectionRestored) "ACTION_SET_TEXT_AND_SELECTION" else "ACTION_SET_TEXT",
            verified = !node.isPassword,
        )
    }

    private fun pasteClipboardOnNode(
        node: AccessibilityNodeInfo,
        textToPaste: String,
        expectedFullText: String,
    ): NodeActionResult {
        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val originalClip = runCatching { clipboard.primaryClip }.getOrNull()
        val temporaryLabel = "$CLIP_LABEL:${CLIP_IDS.incrementAndGet()}"
        val temporaryClip = ClipData.newPlainText(temporaryLabel, textToPaste).apply {
            description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        if (runCatching { clipboard.setPrimaryClip(temporaryClip) }.isFailure) {
            return NodeActionResult.failure("CLIPBOARD_WRITE_FAILED", "写入剪贴板失败")
        }
        val pasteResult = try {
            if (!node.isFocused) runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                var refreshed = runCatching { node.refresh() }.getOrDefault(false)
                if (!refreshed || node.realText() != expectedFullText) {
                    SystemClock.sleep(80L)
                    refreshed = runCatching { node.refresh() }.getOrDefault(false)
                }
                if (refreshed && node.realText() == expectedFullText) {
                    NodeActionResult.success(method = "ACTION_PASTE", verified = true)
                } else {
                    NodeActionResult.outcomeUnknown()
                }
            } else {
                NodeActionResult.failure("ACTION_FAILED", "输入节点拒绝粘贴动作")
            }
        } catch (_: Throwable) {
            NodeActionResult.outcomeUnknown()
        }
        val restored = restoreClipboardIfStillOwned(clipboard, temporaryLabel, originalClip)
        return if (!restored) {
            NodeActionResult.outcomeUnknown().copy(clipboardWritten = true)
        } else {
            pasteResult.copy(clipboardWritten = true)
        }
    }

    private fun restoreClipboardIfStillOwned(
        clipboard: ClipboardManager,
        temporaryLabel: String,
        originalClip: ClipData?,
    ): Boolean {
        val currentClip = runCatching { clipboard.primaryClip }.getOrNull() ?: return false
        if (currentClip.description.label?.toString() != temporaryLabel) return true
        return runCatching {
            if (originalClip != null) clipboard.setPrimaryClip(originalClip) else clipboard.clearPrimaryClip()
        }.isSuccess
    }

    private fun findFocusedEditableNode(displayId: Int): AccessibilityNodeInfo? {
        for (root in nodeCollector.rootsOnDisplay(displayId)) {
            val inputFocus = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            if (inputFocus?.isUsableInputTarget() == true) return inputFocus
            val fallback = nodeCollector.findNode(root) { it.isFocused && it.isUsableInputTarget() }
            if (fallback != null) return fallback
        }
        return null
    }

    private fun AccessibilityNodeInfo.isUsableInputTarget(): Boolean =
        isEditable && isEnabled && isVisibleToUser

    private fun AccessibilityNodeInfo.incrementalTextValidationError(): NodeActionResult? {
        if (isPassword) {
            return NodeActionResult.failure(
                "TEXT_CONTENT_UNAVAILABLE", "当前输入框不允许可靠读取已有文本；请用 replace_text 提供完整值",
            )
        }
        if (!TextEditPlanner.canSafelyReconstruct(false, true, realText().length, textSelectionStart, textSelectionEnd)) {
            return NodeActionResult.failure(
                "TEXT_SELECTION_UNAVAILABLE", "当前输入框未提供可靠光标或选区；请用 replace_text 提供完整值",
            )
        }
        return null
    }

    private fun dispatchGestureResult(
        path: Path,
        durationMs: Long,
        successMethod: String,
        displayId: Int,
        guard: AccessibilityDispatchGuard,
        beforeDispatch: (() -> Boolean)? = null,
    ): NodeActionResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "不能在无障碍主线程同步等待手势")
        }
        if (Thread.currentThread().isInterrupted) {
            return NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "无障碍主线程繁忙，手势已在执行前取消")
        }
        val latch = CountDownLatch(1)
        val gate = MainThreadCallGate()
        val outcome = AtomicReference<GestureDispatch>()
        val posted = mainThread.mainHandler.post {
            if (!gate.tryStart()) {
                latch.countDown()
                return@post
            }
            val gesture = runCatching {
                GestureDescription.Builder().apply {
                    if (displayId != Display.DEFAULT_DISPLAY) setDisplayId(displayId)
                    addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                }.build()
            }.getOrElse {
                outcome.set(GestureDispatch.NOT_DISPATCHED)
                gate.finish()
                latch.countDown()
                return@post
            }
            var dispatched = false
            var dispatchThrew = false
            var targetChanged = false
            val invokeDispatch = {
                try {
                    if (beforeDispatch != null && !beforeDispatch()) {
                        targetChanged = true
                    } else {
                        dispatched = service.dispatchGesture(
                            gesture,
                            object : AccessibilityService.GestureResultCallback() {
                                override fun onCompleted(gestureDescription: GestureDescription?) {
                                    outcome.set(GestureDispatch.COMPLETED)
                                    gate.finish()
                                    latch.countDown()
                                }

                                override fun onCancelled(gestureDescription: GestureDescription?) {
                                    outcome.set(GestureDispatch.CANCELLED)
                                    gate.finish()
                                    latch.countDown()
                                }
                            },
                            GESTURE_CALLBACK_HANDLER,
                        )
                    }
                } catch (_: Throwable) {
                    dispatchThrew = true
                }
            }
            val leaseCurrent = guard.dispatch(displayId, invokeDispatch)
            if (!leaseCurrent) {
                outcome.set(GestureDispatch.STALE_LEASE); gate.finish(); latch.countDown(); return@post
            }
            if (targetChanged) {
                outcome.set(GestureDispatch.TARGET_CHANGED); gate.finish(); latch.countDown(); return@post
            }
            if (dispatchThrew) {
                outcome.set(GestureDispatch.OUTCOME_UNKNOWN); gate.finish(); latch.countDown(); return@post
            }
            if (!dispatched) {
                outcome.set(GestureDispatch.NOT_DISPATCHED); gate.finish(); latch.countDown()
            }
        }
        if (!posted) return NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "无障碍主线程拒绝手势任务")
        val finishedInTime = try {
            latch.await(durationMs + GESTURE_CALLBACK_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finishedInTime) {
            return if (gate.cancelIfPending()) {
                NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "无障碍主线程繁忙，手势已在执行前取消")
            } else {
                NodeActionResult.outcomeUnknown()
            }
        }
        return when (outcome.get()) {
            GestureDispatch.COMPLETED -> NodeActionResult.success(successMethod)
            GestureDispatch.CANCELLED, GestureDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
            GestureDispatch.STALE_LEASE -> displayLeaseExpiredAction()
            GestureDispatch.TARGET_CHANGED -> NodeActionResult.failure("GESTURE_TARGET_CHANGED", "目标已经变化")
            GestureDispatch.NOT_DISPATCHED, null -> NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "系统拒绝手势任务")
        }
    }

    private fun displayLeaseExpiredAction() = NodeActionResult.failure(
        "DISPLAY_LEASE_EXPIRED", "虚拟屏操作所属会话已变化；本次操作未发送，请重新观察后再操作。",
    )

    private companion object {
        const val CLIP_LABEL = "nexo_agent"
        const val GESTURE_CALLBACK_GRACE_MS = 1_500L
        val CLIP_IDS = AtomicLong(0)
        val GESTURE_CALLBACK_THREAD = HandlerThread("agent-gesture-callback").apply {
            isDaemon = true
            start()
        }
        val GESTURE_CALLBACK_HANDLER = Handler(GESTURE_CALLBACK_THREAD.looper)
    }
}
