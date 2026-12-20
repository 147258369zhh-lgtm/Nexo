package io.github.mangi.nexo.agent.device

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityClient
import io.github.mangi.nexo.agent.accessibility.ClipboardReadResult
import io.github.mangi.nexo.agent.accessibility.NodeActionResult
import io.github.mangi.nexo.agent.accessibility.NodeSnapshot
import io.github.mangi.nexo.agent.accessibility.TextWaitQuery
import io.github.mangi.nexo.agent.accessibility.TextWaitSignal
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDeviceBridge
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayBridgeInput
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayFocusObservation
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.DeviceOperationKind
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

class RootShellDeviceController(
    private val logger: AgentLogger,
    private val screenshotExcludedPackages: () -> Set<String>,
    private val rootAvailable: () -> Boolean,
    guiLease: VirtualDisplayLease?,
    private val context: Context?,
    private val accessibilityClient: () -> AgentAccessibilityClient?,
    private val privilegedBridge: PrivilegedDeviceBridge,
    private val shellTransport: DeviceRootShellTransport,
) : AutoCloseable {

    @Volatile private var guiLease: VirtualDisplayLease? = guiLease
    @Volatile private var verifiedInputLease: VirtualDisplayLease? = null

    private val screenCapture = DeviceScreenCaptureCoordinator(logger, context, rootAvailable, shellTransport, privilegedBridge)

    fun updateDisplayLease(lease: VirtualDisplayLease?) {
        if (guiLease != lease) verifiedInputLease = null
        guiLease = lease
    }

    fun recordVerifiedInput(lease: VirtualDisplayLease) {
        if (guiLease == lease && VirtualDisplayController.validate(lease)) verifiedInputLease = lease
    }

    override fun close() = shellTransport.close()

    data class Observation(
        val content: String,
        val image: AgentToolProtocol.ModelImage?,
        val elementObservation: ElementObservation?,
        val coordinateSpace: CoordinateSpace?,
        val screenSize: Pair<Int, Int>? = null,
    )

    data class ElementObservation(
        val id: String,
        val source: ElementSource,
        val packageName: String,
        val windowId: Int?,
        val nodes: List<UiNode>,
        val maxNodes: Int,
        val truncated: Boolean,
        val treeSignature: String = "",
        internal val accessibilitySnapshot: NodeSnapshot? = null,
    )

    enum class ElementSource(val wireName: String) {
        ACCESSIBILITY("accessibility"),
        UIAUTOMATOR("uiautomator"),
        SCREENSHOT("screenshot"),
    }

    data class CoordinateSpace(
        val screenWidth: Int,
        val screenHeight: Int,
        val screenshotWidth: Int,
        val screenshotHeight: Int,
    ) {
        fun fromScreenshot(x: Int, y: Int): ScreenPoint {
            require(screenWidth > 0 && screenHeight > 0) { "屏幕尺寸无效：${screenWidth}x$screenHeight" }
            require(x in 0 until screenshotWidth && y in 0 until screenshotHeight) {
                "截图坐标超出范围：($x,$y) not in ${screenshotWidth}x$screenshotHeight"
            }
            return ScreenPoint(
                (x.toLong() * screenWidth / screenshotWidth).toInt(),
                (y.toLong() * screenHeight / screenshotHeight).toInt(),
            )
        }

        fun summary(): String = "screen=${screenWidth}x$screenHeight,screenshot=${screenshotWidth}x$screenshotHeight"
    }

    data class ScreenPoint(val x: Int, val y: Int)

    fun screenDimensions(displayId: Int = Display.DEFAULT_DISPLAY): Pair<Int, Int> = screenSize(displayId)

    data class UiNode(
        val index: Int,
        val text: String,
        val desc: String,
        val className: String,
        val packageName: String,
        val viewId: String,
        val bounds: Rect,
        val clickable: Boolean,
        val longClickable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val editable: Boolean,
        val password: Boolean,
        val enabled: Boolean,
        val checked: Boolean? = null,
        val selected: Boolean = false,
        val hint: String = "",
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
    }

    fun observe(
        includeScreenshot: Boolean,
        includeUiTree: Boolean,
        maxNodes: Int,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): Observation {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId) && !displayOwnedByGuiRun(displayId)) {
            return Observation(RootDeviceJsonFormatter.displayOwnedByAnotherRun(), null, null, null)
        }
        val accessibility = accessibilityClient()
        if (accessibility == null && !canOperatePrivilegedOrShell(displayId)) {
            return Observation(RootDeviceJsonFormatter.accessibilityUnavailable(), null, null, null)
        }
        val nodeLimit = maxNodes.coerceIn(1, 120)
        val display = screenSize(displayId)
        val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(displayId)
        val focusLease = guiLease?.takeIf { isVirtual && it.displayId == displayId }
        if (isVirtual && focusLease != null) {
            val obs = accessibility?.observeApplicationWindowFocus(displayId) ?: VirtualDisplayFocusObservation.UNAVAILABLE
            VirtualDisplayController.recordFocusObservation(focusLease, obs)
        }
        val focusSnapshot = focusLease?.let { VirtualDisplayController.snapshotFor(it) }
        val observedPackage = accessibility?.currentPackageName(displayId)
        val focus = observedPackage?.takeIf { it.isNotBlank() }?.let { pkg ->
            JSONObject().put("package", pkg).put("component", pkg).put("source", "accessibility")
        } ?: if (isVirtual) {
            val vdPkg = VirtualDisplayController.snapshotFor(guiLease)?.packageName.orEmpty()
            JSONObject().put("package", vdPkg).put("component", vdPkg).put("source", "virtual_display")
        } else shellTransport.focusedWindow(privilegedBridge)
        val elementObservation = if (includeUiTree) {
            val a11ySnapshot = accessibility?.captureNodeSnapshot(nodeLimit, displayId)
            if (a11ySnapshot != null) {
                RootDeviceJsonFormatter.toElementObservation(a11ySnapshot, nodeLimit)
            } else if (shellTransport.canUseShell(displayId) && !isVirtual) {
                val rootNodes = shellTransport.dumpUiNodes(nodeLimit, displayId)
                ElementObservation(
                    id = "u${ROOT_OBSERVATION_IDS.incrementAndGet()}",
                    source = ElementSource.UIAUTOMATOR,
                    packageName = rootNodes.firstOrNull()?.packageName.orEmpty(),
                    windowId = null,
                    nodes = rootNodes,
                    maxNodes = nodeLimit,
                    truncated = rootNodes.size >= nodeLimit,
                    treeSignature = UiAutomatorDumpParser.uiTreeSignature(rootNodes),
                )
            } else null
        } else null
        val nodes = elementObservation?.nodes.orEmpty()
        val needShot = ScreenCapturePolicy.shouldCapture(includeScreenshot, includeUiTree, isVirtual, nodes)
        val capture = if (needShot) {
            screenCapture.captureScreenshot(displayId, guiLease, ::displayOwnedByGuiRun, accessibility, screenshotExcludedPackages())
        } else ScreenCapture.notRequested()
        val image = capture.image
        if (focusLease != null && !VirtualDisplayController.validate(focusLease)) {
            return Observation(RootDeviceJsonFormatter.expiredDisplayLease("observe_screen"), null, null, null)
        }
        val vdCapSnapshot = if (isVirtual) {
            focusSnapshot ?: return Observation(RootDeviceJsonFormatter.expiredDisplayLease("observe_screen"), null, null, null)
        } else null
        val imageWidth = image?.width
        val imageHeight = image?.height
        val coordinateSpace = if (imageWidth != null && imageHeight != null) {
            CoordinateSpace(display.first, display.second, imageWidth, imageHeight)
        } else null
        // Even a Canvas-only screen needs a one-use observation id for OCR, never a made-up target.
        val frame = elementObservation ?: image?.let {
            ElementObservation("s${ROOT_OBSERVATION_IDS.incrementAndGet()}", ElementSource.SCREENSHOT,
                observedPackage.orEmpty(), null, emptyList(), nodeLimit, false)
        }
        val content = RootDeviceJsonFormatter.observationJson(
            displayId, isVirtual, vdCapSnapshot, focusLease, verifiedInputLease, focusSnapshot,
            display, accessibility != null, observedPackage, coordinateSpace, focus, frame, nodes, capture, image,
        )
        return Observation(content, image, frame, coordinateSpace, display)
    }

    fun displayChangeRevision(lease: VirtualDisplayLease): Long? =
        if (VirtualDisplayController.validate(lease)) accessibilityClient()?.displayChangeRevision(lease.displayId, null, 0) else null

    fun observeVirtualDisplayAfterAction(lease: VirtualDisplayLease, previousRevision: Long?, maxNodes: Int): Observation {
        val started = SystemClock.elapsedRealtime()
        val service = accessibilityClient()
        val revision = previousRevision?.let { service?.displayChangeRevision(lease.displayId, it, 220) }
        val waited = SystemClock.elapsedRealtime() - started
        if (!VirtualDisplayController.validate(lease) || guiLease != lease) {
            return Observation(RootDeviceJsonFormatter.expiredDisplayLease("observe_screen"), null, null, null)
        }
        logger.debug {
            "Agent device action=observe_after_action display=${lease.displayId} wait_ms=$waited " +
                "changed=${revision != null && revision != previousRevision}"
        }
        return observe(includeScreenshot = true, includeUiTree = true, maxNodes = maxNodes, displayId = lease.displayId)
    }

    fun tap(x: Int, y: Int, displayId: Int = Display.DEFAULT_DISPLAY, expectedLease: VirtualDisplayLease? = guiLease): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) return RootDeviceJsonFormatter.leaseRejectionJson("tap", expectedLease)
        val service = accessibilityClient()
        if (service == null && !canOperatePrivilegedOrShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
        validatePoint(x, y, displayId)
        val command = "${shellTransport.inputCommandPrefix(displayId)} tap $x $y"
        var triedPrivileged = false
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId) &&
            privilegedBridge.isServerPreferred(privilegedBridge.route(DeviceOperationKind.TAP_COORDINATE, displayId, service != null))
        ) {
            triedPrivileged = true
            handlePrivilegedGesture("tap", privilegedBridge.tryTap(displayId, x, y))?.let { return it }
        }
        val result = service?.gestureTap(x.toFloat(), y.toFloat(), displayId = displayId, expectedLease = expectedLease)
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            return finishVirtualGesture("tap", displayId, expectedLease, command, result) {
                VirtualDisplayController.injectTapRpc(expectedLease, x, y)
            }
        }
        return finishMainGesture("tap", displayId, command, result, triedPrivileged) {
            privilegedBridge.tryTap(displayId, x, y)
        }
    }

    fun longPress(
        x: Int, y: Int, durationMs: Int,
        displayId: Int = Display.DEFAULT_DISPLAY, expectedLease: VirtualDisplayLease? = guiLease,
    ): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) return RootDeviceJsonFormatter.leaseRejectionJson("long_press", expectedLease)
        val service = accessibilityClient()
        if (service == null && !canOperatePrivilegedOrShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
        validatePoint(x, y, displayId)
        val duration = durationMs.coerceIn(300, 3_000)
        val command = "${shellTransport.inputCommandPrefix(displayId)} swipe $x $y $x $y $duration"
        var triedPrivileged = false
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId) &&
            privilegedBridge.isServerPreferred(privilegedBridge.route(DeviceOperationKind.LONG_PRESS_COORDINATE, displayId, service != null))
        ) {
            triedPrivileged = true
            handlePrivilegedGesture("long_press", privilegedBridge.tryLongPress(displayId, x, y, duration))?.let { return it }
        }
        val result = service?.gestureTap(x.toFloat(), y.toFloat(), duration.toLong(), displayId = displayId, expectedLease = expectedLease)
            ?.let { if (it.ok) it.copy(method = "GESTURE_LONG_PRESS") else it }
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            return finishVirtualGesture("long_press", displayId, expectedLease, command, result) {
                VirtualDisplayController.injectLongPressRpc(expectedLease, x, y, duration)
            }
        }
        return finishMainGesture("long_press", displayId, command, result, triedPrivileged) {
            privilegedBridge.tryLongPress(displayId, x, y, duration)
        }
    }

    fun swipe(
        x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int,
        displayId: Int = Display.DEFAULT_DISPLAY, expectedLease: VirtualDisplayLease? = guiLease,
    ): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) return RootDeviceJsonFormatter.leaseRejectionJson("swipe", expectedLease)
        val service = accessibilityClient()
        if (service == null && !canOperatePrivilegedOrShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
        validatePoint(x1, y1, displayId); validatePoint(x2, y2, displayId)
        val duration = durationMs.coerceIn(100, 2_000)
        val command = "${shellTransport.inputCommandPrefix(displayId)} swipe $x1 $y1 $x2 $y2 $duration"
        var triedPrivileged = false
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId) &&
            privilegedBridge.isServerPreferred(privilegedBridge.route(DeviceOperationKind.SWIPE_COORDINATE, displayId, service != null))
        ) {
            triedPrivileged = true
            handlePrivilegedGesture("swipe", privilegedBridge.trySwipe(displayId, x1, y1, x2, y2, duration))?.let { return it }
        }
        val result = service?.gestureSwipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), duration.toLong(), displayId = displayId, expectedLease = expectedLease)
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            return finishVirtualGesture("swipe", displayId, expectedLease, command, result) {
                VirtualDisplayController.injectSwipeRpc(expectedLease, x1, y1, x2, y2, duration)
            }
        }
        return finishMainGesture("swipe", displayId, command, result, triedPrivileged) {
            privilegedBridge.trySwipe(displayId, x1, y1, x2, y2, duration)
        }
    }

    fun scroll(
        direction: String, amount: String = "",
        displayId: Int = Display.DEFAULT_DISPLAY, expectedLease: VirtualDisplayLease? = guiLease,
    ): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) {
            return RootDeviceJsonFormatter.scrollErrorJson("scroll", ScrollDirection.parse(direction), "DISPLAY_LEASE_EXPIRED", "虚拟屏操作所属会话已变化；本次滚动未发送，请重新观察后再操作。")
        }
        val parsed = ScrollDirection.parse(direction)
            ?: return RootDeviceJsonFormatter.scrollErrorJson("scroll", null, "INVALID_ARGUMENT", "direction 仅支持 up/down/left/right")
        val parsedAmount = ScrollAmount.parse(amount)
            ?: return RootDeviceJsonFormatter.scrollErrorJson("scroll", parsed, "INVALID_ARGUMENT", "amount 仅支持 small/page")
        accessibilityClient()?.let { service ->
            return RootDeviceJsonFormatter.scrollActionJson("scroll", service.scrollCurrent(parsed, parsedAmount, displayId = displayId, expectedLease = expectedLease))
        }
        if (!shellTransport.canUseShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
        val beforeNodes = shellTransport.dumpUiNodes(120, displayId)
        val targetBounds = beforeNodes.asSequence().filter(UiNode::scrollable)
            .maxByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }?.bounds
            ?: screenSize(displayId).let { (w, h) -> Rect(0, (h * 0.1f).toInt(), w, (h * 0.9f).toInt()) }
        return shellTransport.executeRootScroll("scroll", parsed, targetBounds, beforeNodes, 120, null, parsedAmount, displayId, expectedLease)
    }

    fun inputText(text: String, displayId: Int = Display.DEFAULT_DISPLAY): String {
        if (text.isEmpty()) return RootDeviceJsonFormatter.errorJson("INVALID_ARGUMENT", "text 不能为空")
        if (text.length > MAX_INPUT_TEXT_CHARS) return RootDeviceJsonFormatter.errorJson("TEXT_TOO_LONG", "input_text 最多支持 $MAX_INPUT_TEXT_CHARS 个字符")
        val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(displayId)
        val lease = guiLease
        if (!isActionLeaseCurrent(displayId, lease)) return RootDeviceJsonFormatter.leaseRejectionJson("input_text", lease)
        val result = accessibilityClient()?.let { s -> dispatchNodeAction(displayId, lease) { s.inputTextFocused(text, displayId = displayId) } }
        if (result != null) {
            if (result.ok) { if (!isVirtual) waitForUiSettle("input_text"); return RootDeviceJsonFormatter.nodeActionJson("input_text", result) }
            if (result.code == "ACTION_OUTCOME_UNKNOWN") return RootDeviceJsonFormatter.nodeActionJson("input_text", result)
        }
        val lastFailure = result?.let { RootDeviceJsonFormatter.nodeActionJson("input_text", it) }
        if (isVirtual) {
            if (result?.code == "ACTION_FAILED") {
                when (VirtualDisplayController.injectPasteTextRpc(lease, text)) {
                    VirtualDisplayBridgeInput.SENT -> return JSONObject(RootDeviceJsonFormatter.okJson("input_text", "virtual_display_paste")).put("chars", text.length).put("clipboard_written", true).toString()
                    VirtualDisplayBridgeInput.UNKNOWN -> return RootDeviceJsonFormatter.bridgeOutcomeUnknown("input_text")
                    VirtualDisplayBridgeInput.NOT_SENT -> Unit
                }
            }
            return lastFailure ?: RootDeviceJsonFormatter.accessibilityUnavailable()
        }
        privilegedBridge.tryInputText(displayId, text)?.let { priv ->
            if (priv.ok) {
                waitForUiSettle("input_text")
                return JSONObject().put("ok", true).put("tool", "input_text").put("chars", text.length).put("executor", priv.executor).toString()
            }
            if (priv.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", priv.message.ifBlank { PRIVILEGED_OUTCOME_UNKNOWN })
        }
        if (rootAvailable()) {
            val ime = shellTransport.tryRootImeInput(text, replaceExisting = false)
            if (ime.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", ime.unknownOutcomeMessage())
            if (ime.exitCode == 0) {
                waitForUiSettle("input_text")
                return JSONObject().put("ok", true).put("tool", "input_text").put("chars", text.length).put("executor", "nexo_virtual_ime").toString()
            }
            if (shellTransport.dumpUiNodes(120, displayId).count { it.focused && it.editable && it.enabled } != 1) {
                return RootDeviceJsonFormatter.errorJson("FOCUS_NOT_CONFIRMED", "Root Shell 文本输入只会在界面中恰好一个可编辑输入框获得焦点时执行")
            }
            val rootRes = shellTransport.inputTextViaRootShell(text, displayId)
            if (rootRes.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", rootRes.unknownOutcomeMessage())
            if (rootRes.output in setOf("ROOT_REVOKED", "ROOT_REQUIRED")) {
                return RootDeviceJsonFormatter.errorJson(rootRes.output, rootRes.output)
            }
            return if (rootRes.exitCode == 0) {
                waitForUiSettle("input_text")
                JSONObject().put("ok", true).put("tool", "input_text").put("chars", text.length).put("executor", "root_shell").toString()
            } else {
                RootDeviceJsonFormatter.errorJson(
                    if (rootRes.output == "INVALID_INPUT_TEXT") "INVALID_INPUT_TEXT" else "INPUT_FAILED",
                    rootRes.output.ifBlank { "exit=${rootRes.exitCode}" },
                )
            }
        }
        if (shellTransport.canUseShell(displayId)) {
            if (shellTransport.dumpUiNodes(120, displayId).count { it.focused && it.editable && it.enabled } != 1) {
                return RootDeviceJsonFormatter.errorJson("FOCUS_NOT_CONFIRMED", "无线调试只会在界面中恰好一个可编辑输入框获得焦点时输入文本")
            }
            val adb = context?.let { WirelessAdbRuntime.inputText(it, text) } ?: return RootDeviceJsonFormatter.errorJson("WIRELESS_ADB_DISABLED", "无线调试当前不可用")
            if (adb.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", ShellTextResult.WIRELESS_ADB_OUTCOME_UNKNOWN)
            return if (adb.ok) {
                waitForUiSettle("input_text")
                JSONObject().put("ok", true).put("tool", "input_text").put("chars", text.length).put("executor", "wireless_adb").toString()
            } else RootDeviceJsonFormatter.errorJson(adb.errorCode.ifBlank { "INPUT_FAILED" }, adb.outputText())
        }
        return lastFailure ?: RootDeviceJsonFormatter.errorJson("ACCESSIBILITY_UNAVAILABLE", "input_text 需要无障碍服务确认真实输入焦点；本次未发送任何按键")
    }

    fun replaceText(text: String, index: Int?, observation: ElementObservation?, displayId: Int = Display.DEFAULT_DISPLAY): String {
        if (text.length > MAX_REPLACE_TEXT_CHARS) return RootDeviceJsonFormatter.errorJson("TEXT_TOO_LONG", "replace_text 最多支持 $MAX_REPLACE_TEXT_CHARS 个字符")
        val targetDisplayId = observation?.accessibilitySnapshot?.displayId ?: displayId
        val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(targetDisplayId)
        val lease = guiLease
        if (!isActionLeaseCurrent(targetDisplayId, lease)) return RootDeviceJsonFormatter.leaseRejectionJson("replace_text", lease)
        var lastFailure: String? = null
        accessibilityClient()?.let { s ->
            val res = dispatchNodeAction(targetDisplayId, lease) { s.setTextNode(observation?.accessibilitySnapshot, index, text, displayId = targetDisplayId) }
            if (res.ok) { if (!isVirtual) waitForUiSettle("replace_text"); return RootDeviceJsonFormatter.nodeActionJson("replace_text", res) }
            if (res.code == "ACTION_OUTCOME_UNKNOWN") return RootDeviceJsonFormatter.nodeActionJson("replace_text", res)
            lastFailure = RootDeviceJsonFormatter.nodeActionJson("replace_text", res)
        }
        if (text.isNotEmpty() && !isVirtual && rootAvailable()) {
            val ime = shellTransport.tryRootImeInput(text, replaceExisting = true)
            if (ime.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", ime.unknownOutcomeMessage())
            if (ime.exitCode == 0) {
                waitForUiSettle("replace_text")
                return JSONObject().put("ok", true).put("tool", "replace_text").put("chars", text.length).put("executor", "nexo_virtual_ime").toString()
            }
        }
        return lastFailure ?: RootDeviceJsonFormatter.errorJson("ACCESSIBILITY_UNAVAILABLE", "replace_text 需要先启用 Nexo Agent 无障碍服务")
    }

    fun clearText(index: Int?, observation: ElementObservation?, displayId: Int = Display.DEFAULT_DISPLAY): String =
        replaceText("", index, observation, displayId = displayId).let { JSONObject(it).put("tool", "clear_text").toString() }

    fun tapElement(observation: ElementObservation, index: Int): String =
        tapElement(observation, index, observation.accessibilitySnapshot?.displayId ?: Display.DEFAULT_DISPLAY, guiLease)

    fun tapElement(observation: ElementObservation, index: Int, displayId: Int, expectedLease: VirtualDisplayLease?): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) return RootDeviceJsonFormatter.expiredDisplayLease("tap_element")
        val snapshot = observation.accessibilitySnapshot
        if (snapshot != null) {
            val service = accessibilityClient() ?: return RootDeviceJsonFormatter.errorJson("ACCESSIBILITY_UNAVAILABLE", "无障碍服务已断开，请重新观察屏幕")
            val res = service.clickNode(snapshot, index, expectedLease)
            if (res.ok && !CanvasRoutingPolicy.isVirtualDisplay(displayId)) waitForUiSettle("tap")
            return RootDeviceJsonFormatter.nodeActionJson("tap_element", res)
        }
        if (!shellTransport.canUseShell(displayId)) return RootDeviceJsonFormatter.rootRequired()
        val resolved = UiAutomatorDumpParser.resolveNode(observation, index) { shellTransport.dumpUiNodes(it) }
            ?: return RootDeviceJsonFormatter.errorJson("STALE_NODE", "无法在当前界面唯一确认目标节点，请重新观察屏幕")
        return RootDeviceJsonFormatter.rewriteTool(tap(resolved.node.centerX, resolved.node.centerY, displayId, expectedLease), "tap_element")
    }

    fun longPressElement(observation: ElementObservation, index: Int, durationMs: Int): String =
        longPressElement(observation, index, durationMs, observation.accessibilitySnapshot?.displayId ?: Display.DEFAULT_DISPLAY, guiLease)

    fun longPressElement(observation: ElementObservation, index: Int, durationMs: Int, displayId: Int, expectedLease: VirtualDisplayLease?): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) return RootDeviceJsonFormatter.expiredDisplayLease("long_press_element")
        val snapshot = observation.accessibilitySnapshot
        if (snapshot != null) {
            val service = accessibilityClient() ?: return RootDeviceJsonFormatter.errorJson("ACCESSIBILITY_UNAVAILABLE", "无障碍服务已断开，请重新观察屏幕")
            val res = service.longClickNode(snapshot, index, durationMs.toLong(), expectedLease)
            if (res.ok && !CanvasRoutingPolicy.isVirtualDisplay(displayId)) waitForUiSettle("long_press")
            return RootDeviceJsonFormatter.nodeActionJson("long_press_element", res)
        }
        if (!shellTransport.canUseShell(displayId)) return RootDeviceJsonFormatter.rootRequired()
        val resolved = UiAutomatorDumpParser.resolveNode(observation, index) { shellTransport.dumpUiNodes(it) }
            ?: return RootDeviceJsonFormatter.errorJson("STALE_NODE", "无法在当前界面唯一确认目标节点，请重新观察屏幕")
        return RootDeviceJsonFormatter.rewriteTool(longPress(resolved.node.centerX, resolved.node.centerY, durationMs, displayId, expectedLease), "long_press_element")
    }

    fun scrollElement(
        observation: ElementObservation, index: Int, direction: String, amount: String = "",
        displayId: Int = observation.accessibilitySnapshot?.displayId ?: Display.DEFAULT_DISPLAY,
        expectedLease: VirtualDisplayLease? = guiLease,
    ): String {
        if (!isActionLeaseCurrent(displayId, expectedLease)) {
            return RootDeviceJsonFormatter.scrollErrorJson("scroll_element", ScrollDirection.parse(direction), "DISPLAY_LEASE_EXPIRED", "虚拟屏操作所属会话已变化；本次滚动未发送，请重新观察后再操作。")
        }
        val parsed = ScrollDirection.parse(direction)
            ?: return RootDeviceJsonFormatter.scrollErrorJson("scroll_element", null, "INVALID_ARGUMENT", "direction 仅支持 up/down/left/right")
        val parsedAmount = ScrollAmount.parse(amount)
            ?: return RootDeviceJsonFormatter.scrollErrorJson("scroll_element", parsed, "INVALID_ARGUMENT", "amount 仅支持 small/page")
        val snapshot = observation.accessibilitySnapshot
        if (snapshot != null) {
            val service = accessibilityClient() ?: return RootDeviceJsonFormatter.scrollErrorJson("scroll_element", parsed, "ACCESSIBILITY_UNAVAILABLE", "无障碍服务已断开，请重新观察屏幕")
            return RootDeviceJsonFormatter.scrollActionJson("scroll_element", service.scrollNode(snapshot, index, parsed, parsedAmount, expectedLease))
        }
        if (!shellTransport.canUseShell(displayId)) return RootDeviceJsonFormatter.rootRequired()
        val resolved = UiAutomatorDumpParser.resolveNode(observation, index) { shellTransport.dumpUiNodes(it) }
            ?: return RootDeviceJsonFormatter.scrollErrorJson("scroll_element", parsed, "STALE_NODE", "无法在当前界面唯一确认滚动目标，请重新观察屏幕")
        if (!resolved.node.scrollable) return RootDeviceJsonFormatter.scrollErrorJson("scroll_element", parsed, "NOT_SCROLLABLE", "指定节点不可滚动")
        return shellTransport.executeRootScroll("scroll_element", parsed, resolved.node.bounds, resolved.currentNodes, observation.maxNodes, index, parsedAmount, displayId, expectedLease)
    }

    fun pressKey(button: String, displayId: Int = Display.DEFAULT_DISPLAY): String {
        val normalized = button.uppercase()
        if (normalized == "PASTE" && !rootAvailable() && !privilegedBridge.canAttemptPrivileged(displayId) && !shellTransport.canUseShell(displayId)) {
            return RootDeviceJsonFormatter.rootRequired()
        }
        val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(displayId)
        val lease = guiLease
        if (!isActionLeaseCurrent(displayId, lease)) return RootDeviceJsonFormatter.leaseRejectionJson("press_key", lease)
        if (isVirtual && normalized in setOf("NOTIFICATIONS", "QUICK_SETTINGS")) {
            return RootDeviceJsonFormatter.errorJson("DISPLAY_KEY_UNSUPPORTED", "系统面板只支持主屏操作；请使用 open_system_panel")
        }
        val keyCodeForRpc = when (normalized) {
            "BACK" -> KeyEvent.KEYCODE_BACK; "HOME" -> KeyEvent.KEYCODE_HOME; "ENTER" -> KeyEvent.KEYCODE_ENTER
            "RECENTS" -> KeyEvent.KEYCODE_APP_SWITCH; "PASTE" -> KeyEvent.KEYCODE_PASTE; else -> null
        }
        var triedPrivileged = false
        if (!isVirtual && keyCodeForRpc != null &&
            privilegedBridge.isServerPreferred(privilegedBridge.route(DeviceOperationKind.PRESS_KEY, displayId, accessibilityClient() != null))
        ) {
            triedPrivileged = true
            privilegedBridge.tryKey(displayId, keyCodeForRpc)?.let { priv ->
                if (priv.ok) {
                    waitForUiSettle("press_key")
                    return JSONObject(RootDeviceJsonFormatter.okJson("press_key", priv.executor)).put("button", normalized).toString()
                }
                if (priv.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", priv.message.ifBlank { PRIVILEGED_OUTCOME_UNKNOWN })
            }
        }
        accessibilityClient()?.let { service ->
            when (normalized) {
                "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS" -> if (!isVirtual) {
                    val res = service.globalActionResult(normalized)
                    if (res.ok) { waitForUiSettle("press_key"); return JSONObject(RootDeviceJsonFormatter.okJson("press_key", "accessibility")).put("button", normalized).toString() }
                    if (res.code == "ACTION_OUTCOME_UNKNOWN") return JSONObject(RootDeviceJsonFormatter.nodeActionJson("press_key", res)).put("button", normalized).toString()
                    if (!canOperatePrivilegedOrShell(displayId)) return RootDeviceJsonFormatter.nodeActionJson("press_key", res)
                }
                "ENTER" -> {
                    val res = dispatchNodeAction(displayId, lease) { service.imeEnter(displayId = displayId) }
                    if (res.ok) { if (!isVirtual) waitForUiSettle("press_key"); return JSONObject(RootDeviceJsonFormatter.nodeActionJson("press_key", res)).put("button", normalized).toString() }
                    if (res.code in setOf("ACTION_OUTCOME_UNKNOWN", "DISPLAY_LEASE_EXPIRED") || !canOperatePrivilegedOrShell(displayId)) {
                        return JSONObject(RootDeviceJsonFormatter.nodeActionJson("press_key", res)).put("button", normalized).toString()
                    }
                }
            }
        }
        if (!isVirtual && !triedPrivileged && keyCodeForRpc != null && privilegedBridge.canAttemptPrivileged(displayId)) {
            privilegedBridge.tryKey(displayId, keyCodeForRpc)?.let { priv ->
                if (priv.ok) {
                    waitForUiSettle("press_key")
                    return JSONObject(RootDeviceJsonFormatter.okJson("press_key", priv.executor)).put("button", normalized).toString()
                }
                if (priv.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", priv.message.ifBlank { PRIVILEGED_OUTCOME_UNKNOWN })
            }
        }
        if (isVirtual && keyCodeForRpc != null && isActionLeaseCurrent(displayId, lease)) {
            when (VirtualDisplayController.injectKeyRpc(lease, keyCodeForRpc)) {
                VirtualDisplayBridgeInput.SENT -> return JSONObject(RootDeviceJsonFormatter.okJson("press_key", "virtual_display_rpc")).put("button", normalized).toString()
                VirtualDisplayBridgeInput.UNKNOWN -> return RootDeviceJsonFormatter.bridgeOutcomeUnknown("press_key")
                VirtualDisplayBridgeInput.NOT_SENT -> Unit
            }
        }
        if (!shellTransport.canUseShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
        val keyCode = when (normalized) {
            "BACK" -> 4; "HOME" -> 3; "ENTER" -> 66; "RECENTS" -> 187; "PASTE" -> 279
            "NOTIFICATIONS" -> return JSONObject(inputCommand("cmd statusbar expand-notifications", "press_key")).put("button", normalized).toString()
            "QUICK_SETTINGS" -> return JSONObject(inputCommand("cmd statusbar expand-settings", "press_key")).put("button", normalized).toString()
            else -> return RootDeviceJsonFormatter.errorJson("INVALID_ARGUMENT", "button 仅支持 BACK/HOME/ENTER/RECENTS/PASTE/NOTIFICATIONS/QUICK_SETTINGS")
        }
        return inputCommandForLease("${shellTransport.inputCommandPrefix(displayId)} keyevent $keyCode", "press_key", displayId, lease)
    }

    private fun checkActive() {
        if (shellTransport.isClosing) throw AgentRunCancelledException()
        RunExecutionScope.current()?.throwIfStopped()
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    fun waitMs(durationMs: Int): String {
        val duration = durationMs.coerceIn(100, 30_000)
        sleepWhileActive(duration.toLong())
        return JSONObject().put("ok", true).put("tool", "wait").put("duration_ms", duration).toString()
    }

    private fun sleepWhileActive(durationMs: Long) {
        val lock = java.util.concurrent.locks.ReentrantLock()
        val wake = lock.newCondition()
        val binding = RunExecutionScope.current()?.registerCancel {
            lock.lock()
            try { wake.signalAll() } finally { lock.unlock() }
        }
        try {
            val start = System.nanoTime()
            lock.lockInterruptibly()
            try {
                var remaining = durationMs
                while (remaining > 0) {
                    checkActive()
                    wake.await(minOf(remaining, 100L), java.util.concurrent.TimeUnit.MILLISECONDS)
                    remaining = durationMs - (System.nanoTime() - start) / 1_000_000L
                }
                checkActive()
            } finally {
                lock.unlock()
            }
        } finally {
            binding?.close()
        }
    }

    fun waitForText(text: String, timeoutMs: Int, includeDesc: Boolean, matchMode: String, displayId: Int = Display.DEFAULT_DISPLAY): String {
        val needle = text.trim()
        if (needle.isBlank()) return RootDeviceJsonFormatter.errorJson("INVALID_ARGUMENT", "text 不能为空")
        if (Looper.getMainLooper().isCurrentThread) return RootDeviceJsonFormatter.errorJson("MAIN_THREAD_WAIT", "请在工作线程等待屏幕文本")
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceIn(500, 60_000)
        val query = TextWaitQuery(needle, includeDesc, matchMode)
        var previous: Long? = null
        var attempts = 0
        val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(displayId)
        while (true) {
            checkActive(); attempts++
            val service = accessibilityClient()
            if (service == null && !shellTransport.canUseShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
            val sample = if (displayId == Display.DEFAULT_DISPLAY) {
                service?.queryMainText(query, previous, (deadline - SystemClock.elapsedRealtime()).coerceIn(0, TextWaitSignal.POLL_MS))
            } else null
            checkActive()
            val useShell = !isVirtual && sample?.allowShellFallback != false && shellTransport.canUseShell(displayId)
            val matchedNode = sample?.match
            val match = when {
                matchedNode != null -> RootDeviceJsonFormatter.toUiNode(matchedNode)
                isVirtual -> service?.queryNodes(120, displayId)?.firstOrNull { query.matches(it.text, it.desc) }?.let(RootDeviceJsonFormatter::toUiNode)
                useShell -> shellTransport.dumpUiNodes(120, displayId).firstOrNull { query.matches(it.text, it.desc) }
                else -> null
            }
            checkActive()
            if (match != null) {
                val matchedNode = RootDeviceJsonFormatter.uiNodeToJson(match, screenSize(displayId)).apply { remove("index"); put("actionable", false) }
                return JSONObject().put("ok", true).put("tool", "wait_for_text").put("attempts", attempts)
                    .put("matched_node", matchedNode).put("note", "等待查询不会发布元素快照；如需节点动作，请重新调用 observe_screen").toString()
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            previous = sample?.revision?.takeUnless { useShell }
            if (previous == null) sleepWhileActive(minOf(remaining, TextWaitSignal.POLL_MS))
        }
        return JSONObject().put("ok", false).put("tool", "wait_for_text").put("code", "TIMEOUT")
            .put("message", "等待文本超时：$needle").put("attempts", attempts).toString()
    }

    fun waitForPackage(packageName: String, timeoutMs: Int, displayId: Int = Display.DEFAULT_DISPLAY): String {
        val target = packageName.trim()
        if (target.isBlank()) return RootDeviceJsonFormatter.errorJson("INVALID_ARGUMENT", "package_name 不能为空")
        val started = System.nanoTime()
        val timeout = timeoutMs.coerceIn(500, 60_000).toLong()
        fun remaining() = timeout - (System.nanoTime() - started) / 1_000_000L
        var attempts = 0; var lastPackage = ""; val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(displayId)
        while (remaining() > 0) {
            checkActive()
            attempts++
            val service = accessibilityClient()
            if (service == null && !canOperatePrivilegedOrShell(displayId)) return RootDeviceJsonFormatter.accessibilityUnavailable()
            lastPackage = service?.currentPackageName(displayId).orEmpty()
            if (lastPackage == target) return JSONObject().put("ok", true).put("tool", "wait_for_package").put("package_name", target).put("attempts", attempts).toString()
            if (!isVirtual) {
                val focus = shellTransport.focusedWindow(privilegedBridge)
                if (focus.optString("package") == target) {
                    return JSONObject().put("ok", true).put("tool", "wait_for_package").put("package_name", target).put("attempts", attempts).put("focus", focus).toString()
                }
            }
            sleepWhileActive(minOf(350L, remaining()))
        }
        return JSONObject().put("ok", false).put("tool", "wait_for_package").put("code", "TIMEOUT")
            .put("message", "等待应用前台超时：$target").put("last_package", lastPackage).put("attempts", attempts).toString()
    }

    fun clipboardSet(context: Context, text: String): String {
        if (text.length > MAX_CLIPBOARD_TEXT_CHARS) return RootDeviceJsonFormatter.errorJson("TEXT_TOO_LONG", "剪贴板文本最多支持 $MAX_CLIPBOARD_TEXT_CHARS 个字符")
        val serviceResult = accessibilityClient()?.copyToClipboard(text)
        val ok = serviceResult?.ok ?: runCatching {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("nexo_agent", text)); true
        }.getOrDefault(false)
        return JSONObject().put("ok", ok).put("tool", "set_clipboard").put("chars", text.length).apply {
            if (!ok) put("code", serviceResult?.code?.ifBlank { null } ?: "CLIPBOARD_WRITE_FAILED").put("message", serviceResult?.message?.ifBlank { null } ?: "写入系统剪贴板失败")
        }.toString()
    }

    fun clipboardGet(context: Context): String {
        val result = accessibilityClient()?.readClipboard() ?: run {
            val clip = runCatching { (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip }.getOrNull()
            if (clip == null || clip.itemCount <= 0) ClipboardReadResult.failure()
            else ClipboardReadResult(true, clip.getItemAt(0).coerceToText(context)?.toString().orEmpty())
        }
        return JSONObject().put("ok", result.ok).put("tool", "get_clipboard").put("text", result.text.take(8_000)).put("truncated", result.text.length > 8_000).apply {
            if (!result.ok) put("code", result.code).put("message", "剪贴板为空，或当前应用无权读取剪贴板")
        }.toString()
    }

    fun pasteText(text: String, displayId: Int = Display.DEFAULT_DISPLAY): String {
        if (text.length > MAX_CLIPBOARD_TEXT_CHARS) return RootDeviceJsonFormatter.errorJson("TEXT_TOO_LONG", "paste_text 最多支持 $MAX_CLIPBOARD_TEXT_CHARS 个字符")
        val lease = guiLease
        if (!isActionLeaseCurrent(displayId, lease)) return RootDeviceJsonFormatter.leaseRejectionJson("paste_text", lease)
        accessibilityClient()?.let { s ->
            val res = dispatchNodeAction(displayId, lease) { s.pasteText(text, displayId = displayId) }
            if (res.ok && !CanvasRoutingPolicy.isVirtualDisplay(displayId)) waitForUiSettle("input_text")
            return RootDeviceJsonFormatter.nodeActionJson("paste_text", res)
        }
        return RootDeviceJsonFormatter.errorJson("ACCESSIBILITY_UNAVAILABLE", "paste_text 需要无障碍服务确认真实输入焦点；本次未修改剪贴板")
    }

    fun openSystemPanel(panel: String): String {
        val normalized = panel.lowercase()
        val action = when (normalized) {
            "notifications", "notification" -> "NOTIFICATIONS"
            "quick_settings", "quicksettings", "settings" -> "QUICK_SETTINGS"
            else -> return RootDeviceJsonFormatter.errorJson("INVALID_ARGUMENT", "panel 仅支持 notifications/quick_settings")
        }
        accessibilityClient()?.let { s ->
            val res = s.globalActionResult(action)
            if (res.ok) { waitForUiSettle("press_key"); return JSONObject(RootDeviceJsonFormatter.okJson("open_system_panel", "accessibility")).put("panel", normalized).toString() }
            if (res.code == "ACTION_OUTCOME_UNKNOWN") return JSONObject(RootDeviceJsonFormatter.nodeActionJson("open_system_panel", res)).put("panel", normalized).toString()
            if (!shellTransport.canUseShell(Display.DEFAULT_DISPLAY)) return RootDeviceJsonFormatter.nodeActionJson("open_system_panel", res)
        }
        if (!shellTransport.canUseShell(Display.DEFAULT_DISPLAY)) return RootDeviceJsonFormatter.accessibilityUnavailable()
        return inputCommand(if (action == "NOTIFICATIONS") "cmd statusbar expand-notifications" else "cmd statusbar expand-settings", "open_system_panel")
    }

    private fun handlePrivilegedGesture(tool: String, res: PrivilegedOpResult?): String? {
        if (res == null) return null
        if (res.ok) { waitForUiSettle(tool); return RootDeviceJsonFormatter.okJson(tool, res.executor) }
        if (res.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", res.message.ifBlank { PRIVILEGED_OUTCOME_UNKNOWN })
        return null
    }

    private fun finishMainGesture(
        tool: String,
        displayId: Int,
        command: String,
        result: NodeActionResult?,
        triedPrivileged: Boolean = false,
        privilegedFallback: () -> PrivilegedOpResult? = { null },
    ): String {
        if (result != null) {
            if (result.ok) { waitForUiSettle(tool); return RootDeviceJsonFormatter.nodeActionJson(tool, result) }
            if (!GestureFallbackPolicy.mayFallbackToRoot(result.code) || !canOperatePrivilegedOrShell(displayId)) {
                return RootDeviceJsonFormatter.nodeActionJson(tool, result)
            }
        }
        if (!triedPrivileged && !CanvasRoutingPolicy.isVirtualDisplay(displayId) && privilegedBridge.canAttemptPrivileged(displayId)) {
            handlePrivilegedGesture(tool, privilegedFallback())?.let { return it }
        }
        if (!shellTransport.canUseShell(displayId)) {
            return result?.let { RootDeviceJsonFormatter.nodeActionJson(tool, it) }
                ?: RootDeviceJsonFormatter.accessibilityUnavailable()
        }
        return inputCommand(command, tool)
    }

    private fun finishVirtualGesture(
        tool: String, displayId: Int, lease: VirtualDisplayLease?, command: String,
        accessibility: NodeActionResult?, bridge: () -> VirtualDisplayBridgeInput,
    ): String {
        if (accessibility != null && !GestureFallbackPolicy.mayFallbackToRoot(accessibility.code)) return RootDeviceJsonFormatter.nodeActionJson(tool, accessibility)
        return when (bridge()) {
            VirtualDisplayBridgeInput.SENT -> RootDeviceJsonFormatter.okJson(tool, "virtual_display_rpc")
            VirtualDisplayBridgeInput.UNKNOWN -> RootDeviceJsonFormatter.bridgeOutcomeUnknown(tool)
            VirtualDisplayBridgeInput.NOT_SENT -> {
                if (shellTransport.canUseShell(displayId)) inputCommandForLease(command, tool, displayId, lease)
                else accessibility?.let { RootDeviceJsonFormatter.nodeActionJson(tool, it) } ?: RootDeviceJsonFormatter.accessibilityUnavailable()
            }
        }
    }

    private fun screenSize(displayId: Int = Display.DEFAULT_DISPLAY): Pair<Int, Int> =
        shellTransport.screenSize(displayId, guiLease, accessibilityClient())

    private fun inputCommand(command: String, tool: String, lease: VirtualDisplayLease? = null): String =
        shellTransport.executeInputCommandJson(command, tool, lease, ::waitForUiSettle)

    private fun inputCommandForLease(command: String, tool: String, displayId: Int, expectedLease: VirtualDisplayLease?): String {
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) return inputCommand(command, tool)
        if (expectedLease == null || !isActionLeaseCurrent(displayId, expectedLease)) return RootDeviceJsonFormatter.leaseRejectionJson(tool, expectedLease)
        return inputCommand(command, tool, expectedLease)
    }

    private fun dispatchNodeAction(
        displayId: Int, lease: VirtualDisplayLease?, action: () -> NodeActionResult,
    ): NodeActionResult {
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) return action()
        var result: NodeActionResult? = null
        VirtualDisplayController.dispatchIfLeaseCurrent(lease) { result = action() }
        return result ?: NodeActionResult.failure("DISPLAY_LEASE_EXPIRED", "虚拟屏操作所属会话已变化，请重新观察后再操作。")
    }

    private fun canOperatePrivilegedOrShell(displayId: Int): Boolean =
        shellTransport.canUseShell(displayId) || privilegedBridge.canAttemptPrivileged(displayId)

    private fun waitForUiSettle(tool: String) {
        val timeout = when (tool) { "tap", "long_press", "press_key" -> 350L; "swipe" -> 650L; "input_text" -> 500L; else -> 250L }
        val service = accessibilityClient()
        if (service == null) {
            sleepWhileActive(timeout)
            return
        }
        val started = SystemClock.elapsedRealtime()
        var revision = service.displayChangeRevision(Display.DEFAULT_DISPLAY, null, 0)
        if (revision == null) {
            sleepWhileActive(timeout)
            return
        }
        while (true) {
            checkActive()
            val remaining = timeout - (SystemClock.elapsedRealtime() - started)
            if (remaining <= 0) return
            val wait = minOf(remaining, 250L)
            val next = service.displayChangeRevision(Display.DEFAULT_DISPLAY, revision, wait)
            checkActive()
            if (next == null) {
                sleepWhileActive((timeout - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(0))
                return
            }
            if (next == revision) return
            revision = next
        }
    }

    private fun validatePoint(x: Int, y: Int, displayId: Int = Display.DEFAULT_DISPLAY) {
        val (w, h) = screenSize(displayId)
        require(x in 0 until w && y in 0 until h) { "坐标超出屏幕范围：($x,$y) not in ${w}x$h" }
    }

    private fun displayOwnedByGuiRun(displayId: Int): Boolean =
        guiLease?.let { it.displayId == displayId && VirtualDisplayController.validate(it) } == true

    private fun isActionLeaseCurrent(displayId: Int, lease: VirtualDisplayLease?): Boolean =
        !CanvasRoutingPolicy.isVirtualDisplay(displayId) || (lease != null && lease.displayId == displayId && VirtualDisplayController.canDispatchAgentInput(lease))

    companion object {
        private const val PRIVILEGED_OUTCOME_UNKNOWN = "特权服务连接中断，动作可能已经执行。请先重新观察，避免重复操作。"
        private const val MAX_INPUT_TEXT_CHARS = 1_000
        private const val MAX_REPLACE_TEXT_CHARS = 4_000
        private const val MAX_CLIPBOARD_TEXT_CHARS = 20_000
        private val ROOT_OBSERVATION_IDS = AtomicLong(0)
    }
}
