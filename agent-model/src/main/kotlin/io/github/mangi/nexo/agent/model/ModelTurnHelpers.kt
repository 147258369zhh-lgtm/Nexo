package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
import org.json.JSONArray
import org.json.JSONObject

fun deferredForSteering(call: AgentToolProtocol.ToolCall) = AgentToolProtocol.ToolResult(
    JSONObject().put("ok", false).put("status", "not_executed").put("code", "USER_UPDATED_TASK")
        .put("message", "用户已补充要求，本次调用未执行。请结合最新要求和已有结果继续。").toString(),
    sensitive = AgentSensitiveToolPolicy.isSensitive(call.name),
)

fun hasTransientAssistantPrefill(messages: JSONArray): Boolean =
    (0 until messages.length()).any { index ->
        messages.optJSONObject(index)?.let(PromptRuntimeHooks::isTransientPrefill) == true
    }

fun stripTransientAssistantPrefill(messages: JSONArray) {
    for (index in messages.length() - 1 downTo 0) {
        val item = messages.optJSONObject(index) ?: continue
        if (PromptRuntimeHooks.isTransientPrefill(item)) {
            messages.remove(index)
        }
    }
}

fun failedToolResult(failure: Exception): AgentToolProtocol.ToolResult =
    AgentToolProtocol.ToolResult(
        JSONObject().put("ok", false).put("code", "TOOL_ERROR")
            .put("message", failure.message ?: failure.javaClass.simpleName).toString(),
    )

fun cancelledToolResult(): AgentToolProtocol.ToolResult = AgentToolProtocol.ToolResult(
    content = JSONObject()
        .put("ok", false)
        .put("code", "TOOL_CANCELLED")
        .put("message", "已停止；该只读调用未执行")
        .toString(),
)

fun subagentType(toolCall: AgentToolProtocol.ToolCall): String =
    runCatching { JSONObject(toolCall.argumentsJson).optString("subagent_type") }
        .getOrDefault("").ifBlank { "subagent" }
