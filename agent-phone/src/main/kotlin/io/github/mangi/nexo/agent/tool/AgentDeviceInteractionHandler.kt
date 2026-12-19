package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.graphics.Rect
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.Locale
import java.util.concurrent.CancellationException
import org.json.JSONObject

/** Executes accessibility gestures against the host's current display and observation snapshot. */
class AgentDeviceInteractionHandler(
    private val host: Host,
    private val runIdProvider: () -> String,
    private val feedback: Feedback,
    private val otpVault: OtpPlaceholderVault = OtpPlaceholderVault.Default,
    private val directInputText: ((String, Int) -> String)? = null,
) {
    interface Feedback {
        fun <T> around(area: Rect, gesture: () -> T): T
        fun tap(context: Context, x: Int, y: Int)
        fun longPress(context: Context, x: Int, y: Int, durationMs: Int)
        fun swipe(context: Context, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int)
    }

    interface Host {
        val context: Context
        val deviceController: RootShellDeviceController
        fun activeDisplayLease(): VirtualDisplayLease?
        fun activeDisplayId(): Int
        fun displayLeaseForAction(displayId: Int): VirtualDisplayLease?
        fun coordinateSpace(): RootShellDeviceController.CoordinateSpace?
        fun elementObservation(args: JSONObject): RootShellDeviceController.ElementObservation?
        fun observationError(args: JSONObject): String
    }

    fun tap(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val point = convertPoint(args.getInt("x"), args.getInt("y"), args.optString("coordinate_space"), displayId)
        return clearOverlay(displayId, point) {
            showTap(point.x, point.y, displayId)
            host.deviceController.tap(point.x, point.y, displayId, expectedLease)
        }
    }

    fun tapArea(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val x1 = args.getInt("x1")
        val y1 = args.getInt("y1")
        val x2 = args.getInt("x2")
        val y2 = args.getInt("y2")
        val coordinateSpace = args.optString("coordinate_space")
        val first = convertPoint(x1, y1, coordinateSpace, displayId)
        val second = convertPoint(x2, y2, coordinateSpace, displayId)
        val point = AgentCoordinateMapper.center(first, second)
        return clearOverlay(displayId, point) {
            showTap(point.x, point.y, displayId)
            host.deviceController.tap(point.x, point.y, displayId, expectedLease)
        }
    }

    fun tapElement(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val index = args.optInt("index", -1)
        val observation = host.elementObservation(args) ?: return host.observationError(args)
        val node = observation.nodes.firstOrNull { it.index == index }
            ?: return errorResult("INVALID_NODE_INDEX", "观察快照中不存在节点 index=$index")
        val result = clearOverlay(displayId, RootShellDeviceController.ScreenPoint(node.centerX, node.centerY)) {
            host.deviceController.tapElement(observation, index, displayId, expectedLease)
        }
        if (isOkJson(result)) {
            showTap(node.centerX, node.centerY, displayId)
        }
        return result
    }

    fun longPressElement(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val index = args.optInt("index", -1)
        val observation = host.elementObservation(args) ?: return host.observationError(args)
        val node = observation.nodes.firstOrNull { it.index == index }
        val durationMs = args.optInt("duration_ms", 800)
        if (node == null) return errorResult("INVALID_NODE_INDEX", "观察快照中不存在节点 index=$index")
        val result = clearOverlay(displayId, RootShellDeviceController.ScreenPoint(node.centerX, node.centerY)) {
            host.deviceController.longPressElement(observation, index, durationMs, displayId, expectedLease)
        }
        if (isOkJson(result)) {
            showLongPress(node.centerX, node.centerY, durationMs, displayId)
        }
        return result
    }

    fun longPress(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val point = convertPoint(args.getInt("x"), args.getInt("y"), args.optString("coordinate_space"), displayId)
        val durationMs = args.optInt("duration_ms", 800)
        return clearOverlay(displayId, point) {
            showLongPress(point.x, point.y, durationMs, displayId)
            host.deviceController.longPress(point.x, point.y, durationMs, displayId, expectedLease)
        }
    }

    fun swipe(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val coordinateSpace = args.optString("coordinate_space")
        val start = convertPoint(args.getInt("x1"), args.getInt("y1"), coordinateSpace, displayId)
        val end = convertPoint(args.getInt("x2"), args.getInt("y2"), coordinateSpace, displayId)
        val durationMs = args.optInt("duration_ms", 500)
        return clearOverlay(displayId, start, end) {
            showSwipe(start.x, start.y, end.x, end.y, durationMs, displayId)
            host.deviceController.swipe(start.x, start.y, end.x, end.y, durationMs, displayId, expectedLease)
        }
    }

    fun scrollElement(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val expectedLease = host.displayLeaseForAction(displayId)
        val observation = host.elementObservation(args) ?: return host.observationError(args)
        return host.deviceController.scrollElement(
            observation = observation,
            index = args.optInt("index", -1),
            direction = args.optString("direction"),
            amount = args.optString("amount"),
            displayId = displayId,
            expectedLease = expectedLease,
        )
    }

    fun scroll(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        return host.deviceController.scroll(args.optString("direction"), args.optString("amount"), displayId,
            host.displayLeaseForAction(displayId))
    }

    /**
     * 统一的文本输入：replace（默认）整体替换为 text，text 为空即清空；append 在光标处插入。
     * 指定 index 时先确认节点来自最近一次观察；不指定时作用于当前输入焦点。
     * submit=true 在写入成功后按输入法回车，用于搜索、发送等提交动作。
     */
    fun typeText(args: JSONObject): String {
        val displayId = host.activeDisplayId()
        val text = args.requiredText("text")
        val mode = args.optString("mode", "replace").trim().lowercase(Locale.ROOT).ifBlank { "replace" }
        val written = when (mode) {
            "replace" -> replaceText(args)
            "append" -> {
                if (text.isEmpty()) return errorResult("INVALID_ARGUMENT", "append 模式的 text 不能为空")
                if (args.optNullableInt("index") != null) {
                    return errorResult("INVALID_ARGUMENT", "append 只作用于当前输入焦点；要写入指定输入框请用 mode=replace")
                }
                // 长文本走选区插入加粘贴回退，比逐字键入更稳定。
                if (text.length > TYPE_TEXT_INCREMENTAL_CHARS) pasteText(args)
                else executeWithOtpResolution(text) { resolved -> host.deviceController.inputText(resolved, displayId) }
            }
            else -> return errorResult("INVALID_ARGUMENT", "mode 只能是 replace 或 append")
        }
        val json = runCatching { JSONObject(written) }.getOrNull() ?: return written
        json.put("tool", "type_text").put("mode", mode)
        if (!json.optBoolean("ok") || !args.optBoolean("submit")) return json.toString()
        val submitted = submitReceipt { host.deviceController.pressKey("ENTER", displayId) }
        json.put("submitted", submitted?.optBoolean("ok") == true)
        if (submitted?.optBoolean("ok") != true) {
            // The write already succeeded. Confirm the previous submit before sending another one.
            val code = submitted?.optString("code").orEmpty().ifBlank { "ACTION_OUTCOME_UNKNOWN" }
            json.put("submit_error", code)
            if (code == "ACTION_OUTCOME_UNKNOWN") {
                json.put("submit_status", "unknown")
                    .put("submit_message", "文本已写入，回车可能已执行。请先核对结果，避免重复提交。")
            }
        }
        return json.toString()
    }

    fun inputText(args: JSONObject): String {
        val text = args.requiredText("text")
        if (text.length > 1_000) {
            return errorResult("TEXT_TOO_LONG", "input_text 最多支持 1000 个字符")
        }
        return when (args.optString("mode", "append").lowercase(Locale.ROOT)) {
            "replace" -> replaceText(args)
            "paste" -> pasteText(args)
            else -> executeWithOtpResolution(text) { resolved ->
                directInputText?.invoke(resolved, host.activeDisplayId())
                    ?: host.deviceController.inputText(resolved, host.activeDisplayId())
            }
        }
    }

    fun replaceText(args: JSONObject): String {
        val index = args.optNullableInt("index")
        val observation = if (index != null) {
            host.elementObservation(args) ?: return host.observationError(args)
        } else {
            null
        }
        return executeWithOtpResolution(args.requiredText("text")) { resolved ->
            host.deviceController.replaceText(
                text = resolved,
                index = index,
                observation = observation,
                displayId = host.activeDisplayId(),
            )
        }
    }

    fun clearText(args: JSONObject): String {
        val index = args.optNullableInt("index")
        val observation = if (index != null) {
            host.elementObservation(args) ?: return host.observationError(args)
        } else {
            null
        }
        return host.deviceController.clearText(index = index, observation = observation, displayId = host.activeDisplayId())
    }

    fun setClipboard(args: JSONObject): String =
        host.deviceController.clipboardSet(host.context, args.requiredText("text"))

    fun getClipboard(): String =
        host.deviceController.clipboardGet(host.context)

    fun pasteText(args: JSONObject): String =
        executeWithOtpResolution(args.requiredText("text")) { resolved ->
            host.deviceController.pasteText(resolved, host.activeDisplayId())
        }

    private fun executeWithOtpResolution(rawText: String, inject: (String) -> String): String {
        val runId = SmsCodeResult.runKey(runIdProvider())
        val resolution = otpVault.resolveForKeystroke(runId, rawText)
        if (resolution.expiredPlaceholders.isNotEmpty()) {
            return errorResult("OTP_PLACEHOLDER_EXPIRED", "验证码占位符已过期或不存在，请重新调用 read_sms_code 获取最新验证码")
        }
        val rawResult = inject(resolution.resolvedText)
        if (!resolution.containedOtpPlaceholder) return rawResult
        return otpVault.redactForPersistence(resolution.redactEcho(rawResult), runId)
    }

    fun waitForText(args: JSONObject): String =
        host.deviceController.waitForText(
            text = args.requiredText("text"),
            timeoutMs = args.optInt("timeout_ms", 10_000),
            includeDesc = args.optBoolean("include_desc", true),
            matchMode = args.optString("match", "contains"),
            displayId = host.activeDisplayId(),
        )

    fun waitForPackage(args: JSONObject): String =
        host.deviceController.waitForPackage(
            packageName = args.optString("package_name"),
            timeoutMs = args.optInt("timeout_ms", 10_000),
            displayId = host.activeDisplayId(),
        )

    fun pressKey(args: JSONObject): String = host.deviceController.pressKey(args.optString("button"), host.activeDisplayId())

    fun wait(args: JSONObject): String = host.deviceController.waitMs(args.optInt("duration_ms", 1_000))

    private fun JSONObject.optNullableInt(name: String): Int? =
        if (has(name) && !isNull(name)) optInt(name) else null

    private fun convertPoint(x: Int, y: Int, coordinateSpace: String, displayId: Int): RootShellDeviceController.ScreenPoint {
        return AgentCoordinateMapper.map(x, y, coordinateSpace, host.coordinateSpace()) {
            host.deviceController.screenDimensions(displayId)
        }
    }

    private fun <T> clearOverlay(displayId: Int, vararg points: RootShellDeviceController.ScreenPoint, gesture: () -> T): T {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) return gesture()
        val area = Rect(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x } + 1, points.maxOf { it.y } + 1)
        return feedback.around(area, gesture)
    }

    private fun showTap(x: Int, y: Int, displayId: Int) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitTapEffect(x, y, longPress = false, lease = host.activeDisplayLease())
        } else feedback.tap(host.context, x, y)
    }

    private fun showLongPress(x: Int, y: Int, durationMs: Int, displayId: Int) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitTapEffect(x, y, longPress = true, lease = host.activeDisplayLease())
        } else feedback.longPress(host.context, x, y, durationMs)
    }

    private fun showSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int, displayId: Int) {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.emitSwipeEffect(x1, y1, x2, y2, durationMs, lease = host.activeDisplayLease())
        } else feedback.swipe(host.context, x1, y1, x2, y2, durationMs)
    }

    private fun isOkJson(result: String): Boolean =
        runCatching { JSONObject(result).optBoolean("ok", false) }.getOrDefault(false)

    private fun errorResult(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private companion object {
        const val TYPE_TEXT_INCREMENTAL_CHARS = 200
    }
}

internal fun submitReceipt(pressEnter: () -> String): JSONObject? = try {
    JSONObject(pressEnter())
} catch (failure: Exception) {
    if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException) throw failure
    // The write succeeded but the submit outcome cannot be verified.
    null
}
