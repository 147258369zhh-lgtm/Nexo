package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.cloud.CloudApiException
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Coordinates current-screen OCR while the host owns and validates observation state. */
class AgentCloudScreenOcrHandler(
    private val claimScreenshot: (JSONObject, Any?, Boolean) -> ScreenshotClaim,
    private val recognizeOffline: suspend (AgentToolProtocol.ModelImage) -> JSONObject? = { null },
    private val beforeUpload: () -> ToolExecutionDecision,
    private val isClosed: () -> Boolean,
    private val isDisplayCurrent: (Any) -> Boolean,
    private val executeCloudDocumentOcr: suspend (AgentToolProtocol.ToolCall, JSONObject, AgentToolProtocol.ModelImage) -> AgentToolProtocol.ToolResult,
) {
    data class ScreenshotClaim(
        val token: Any,
        val image: AgentToolProtocol.ModelImage?,
        val error: String? = null,
    )

    suspend fun execute(call: AgentToolProtocol.ToolCall, args: JSONObject): AgentToolProtocol.ToolResult {
        val initial = claimScreenshot(args, null, false)
        initial.error?.let { return text(it) }

        if (isClosed()) throw AgentRunCancelledException()
        val local = initial.image?.let { recognizeOffline(it) }
        if (local == null) when (val decision = beforeUpload()) {
            ToolExecutionDecision.Allow -> Unit
            is ToolExecutionDecision.Reject -> return text(error(decision.code, decision.message))
        }

        val consumed = claimScreenshot(args, initial.token, true)
        consumed.error?.let { return text(it) }
        if (consumed.token !== initial.token) {
            return text(error("NO_OBSERVATION", "上传前显示状态已变化，请重新观察屏幕后再识别"))
        }
        val image = consumed.image ?: return text(error(
            "SCREENSHOT_REQUIRED", "请先调用 observe_screen(include_screenshot=true) 获取当前截图",
        ))
        if (isClosed()) throw AgentRunCancelledException()
        if (!isDisplayCurrent(initial.token)) {
            return text(error("NO_OBSERVATION", "上传前显示状态已变化，请重新观察屏幕后再识别"))
        }

        if (local != null) {
            return AgentToolProtocol.ToolResult(
                local.put("ok", true).put("operation", "ocr").put("uploaded", false)
                    .put("observation_id", args.optString("observation_id")).toString(),
                sensitive = true, boundarySensitive = true,
            )
        }
        return try {
            executeCloudDocumentOcr(call, args, image)
        } catch (failure: CloudApiException) {
            AgentToolProtocol.ToolResult(failure.toJson().toString(), sensitive = true)
        } catch (failure: AgentRunCancelledException) {
            throw failure
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || failure is InterruptedException) throw failure
            text(error("CLOUD_OPERATION_FAILED", "当前云 OCR 请求未完成"))
        }
    }

    private fun text(content: String) = AgentToolProtocol.ToolResult(content)

    private fun error(code: String, message: String) = JSONObject()
        .put("ok", false).put("code", code).put("message", message).toString()
}
