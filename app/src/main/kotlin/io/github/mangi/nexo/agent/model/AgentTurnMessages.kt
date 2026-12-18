package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import org.json.JSONArray
import org.json.JSONObject

internal fun deferredForSteering(call: AgentToolProtocol.ToolCall) = AgentToolProtocol.ToolResult(
    JSONObject().put("ok", false).put("status", "not_executed").put("code", "USER_UPDATED_TASK")
        .put("message", "用户已补充要求，本次调用未执行。请结合最新要求和已有结果继续。").toString(),
    sensitive = AgentSensitiveToolPolicy.isSensitive(call.name),
)

internal fun hasTransientAssistantPrefill(messages: JSONArray): Boolean =
    (0 until messages.length()).any { index ->
        messages.optJSONObject(index)?.let(io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks::isTransientPrefill) == true
    }

internal fun stripTransientAssistantPrefill(messages: JSONArray) {
    for (index in messages.length() - 1 downTo 0) {
        val item = messages.optJSONObject(index) ?: continue
        if (io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks.isTransientPrefill(item)) {
            messages.remove(index)
        }
    }
}

internal fun failedToolResult(failure: Exception): AgentToolProtocol.ToolResult =
    AgentToolProtocol.ToolResult(
        JSONObject().put("ok", false).put("code", "TOOL_ERROR")
            .put("message", failure.message ?: failure.javaClass.simpleName).toString(),
    )

internal fun cancelledToolResult(): AgentToolProtocol.ToolResult = AgentToolProtocol.ToolResult(
    content = JSONObject()
        .put("ok", false)
        .put("code", "TOOL_CANCELLED")
        .put("message", "已停止；该只读调用未执行")
        .toString(),
)

internal fun subagentType(toolCall: AgentToolProtocol.ToolCall): String =
    runCatching { JSONObject(toolCall.argumentsJson).optString("subagent_type") }
        .getOrDefault("").ifBlank { "subagent" }

internal fun ProviderEvent.toAgentEvent(round: Int): AgentEvent? =
    when (this) {
        ProviderEvent.RequestStarted -> AgentEvent.ProviderRequestStarted(round)
        is ProviderEvent.ResponseHeaders -> AgentEvent.ProviderResponseStarted(
            round = round,
            httpCode = httpCode,
            upstreamProvider = upstreamProvider,
            upstreamAccount = upstreamAccount,
            upstreamModel = upstreamModel,
            routeFallback = routeFallback,
        )
        is ProviderEvent.BlockStart -> AgentEvent.AssistantBlockStart(
            round = round,
            kind = kind.toRuntimeKind(),
            index = index,
            blockId = blockId,
            name = name,
        )
        is ProviderEvent.BlockDelta -> AgentEvent.AssistantBlockDelta(
            round = round,
            kind = kind.toRuntimeKind(),
            index = index,
            deltaChars = delta.length,
            delta = delta,
        )
        is ProviderEvent.BlockEnd -> AgentEvent.AssistantBlockEnd(
            round = round,
            kind = kind.toRuntimeKind(),
            index = index,
            blockId = blockId,
            name = name,
            contentChars = content.length,
            replacementContent = content.takeIf { replaceContent },
        )
        is ProviderEvent.Usage -> AgentEvent.UsageReceived(round = round, usage = usage)
        is ProviderEvent.HostedToolStarted -> AgentEvent.HostedToolStarted(
            round = round,
            toolCallId = id,
            name = name,
        )
        is ProviderEvent.HostedToolFinished -> AgentEvent.HostedToolFinished(
            round = round,
            toolCallId = id,
            name = name,
            success = success,
        )
        is ProviderEvent.SearchSuggestions -> AgentEvent.SearchSuggestions(round, index, html)
        is ProviderEvent.Completed -> null
    }

private fun AssistantBlockKind.toRuntimeKind(): AgentEvent.AssistantBlockKind =
    when (this) {
        AssistantBlockKind.TEXT -> AgentEvent.AssistantBlockKind.TEXT
        AssistantBlockKind.THINKING -> AgentEvent.AssistantBlockKind.THINKING
        AssistantBlockKind.TOOL_CALL -> AgentEvent.AssistantBlockKind.TOOL_CALL
    }
