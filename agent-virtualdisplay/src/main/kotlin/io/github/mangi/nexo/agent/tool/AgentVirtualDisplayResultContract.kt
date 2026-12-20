package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import org.json.JSONObject

/** Stable tool result formatting for virtual-display launch state and failures. */
object AgentVirtualDisplayResultContract {
    fun failure(code: String, snapshot: VirtualDisplaySnapshot? = null): String {
        val detail = when (code) {
            "VIRTUAL_DISPLAY_DISABLED" -> "虚拟屏未启用"
            "VIRTUAL_DISPLAY_BACKEND_UNAVAILABLE" -> "虚拟屏需要已授权的 Root 或已连接的系统后端"
            "VIRTUAL_APP_CONFLICT" -> "目标是主屏专用界面，或正在手机主屏前台使用"
            "VIRTUAL_DISPLAY_CREATE_FAILED", "FRAME_SOURCE_CREATE_FAILED" -> "无法创建虚拟屏或图像源"
            "LAUNCH_REJECTED" -> "系统拒绝在虚拟屏启动此应用"
            "LAUNCH_UNCONFIRMED" -> "启动结果未确认，请先检查画面，不要重复启动"
            "HANDOFF_UNCONFIRMED" -> "原应用移交结果未确认，请先检查画面"
            "DISPLAY_OR_BRIDGE_LOST" -> "虚拟屏或后端连接已中断"
            else -> "虚拟屏启动未完成，请检查应用、连接或当前会话"
        }
        return JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", "$detail；本次未切换到主屏。")
            .apply { snapshot?.let { addReadiness(this, it) } }
            .toString()
    }

    fun addReadiness(result: JSONObject, snapshot: VirtualDisplaySnapshot): JSONObject = result.apply {
        put("readiness", snapshot.readiness.name.lowercase())
        snapshot.failureReason?.let { put("display_failure", it) }
        put("input_ready", snapshot.canTryInput && !snapshot.userControlling && !snapshot.needsIntervention)
        put("backend", snapshot.backend.name.lowercase())
        put("session_id", snapshot.sessionId)
    }

    /** The screenshot bytes travel in ToolResult.images, alongside this structured receipt. */
    fun addObservation(
        result: JSONObject,
        ocr: JSONObject?,
        uiTree: JSONObject?,
        screenshotAvailable: Boolean,
    ): JSONObject = result.apply {
        put("observation", JSONObject()
            .put("ocr", ocr ?: JSONObject.NULL)
            .put("ui_tree", uiTree ?: JSONObject.NULL)
            .put("screenshot_available", screenshotAvailable))
    }
}
