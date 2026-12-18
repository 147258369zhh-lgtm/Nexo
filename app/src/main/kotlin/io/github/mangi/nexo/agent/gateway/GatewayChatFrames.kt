package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.agent.model.AssistantBlockKind
import io.github.mangi.nexo.agent.model.AssistantStopReason
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import org.json.JSONArray
import org.json.JSONObject

/** Projects the shared provider events once, so all three public streaming protocols agree. */
internal class GatewayChatFrames(
    requestId: String,
    private val model: String,
    private val emit: (JSONObject) -> Unit,
) {
    private val id = "chatcmpl-$requestId"
    private val created = System.currentTimeMillis() / 1000L
    private val toolIndices = linkedMapOf<Int, Int>()
    private val streamedKinds = mutableSetOf<AssistantBlockKind>()
    private val blocks = mutableMapOf<Pair<AssistantBlockKind, Int>, StringBuilder>()
    private var retained = 0
    var usage: AgentTokenUsage? = null
        private set

    fun start() = emit(chunk(JSONObject().put("role", "assistant")))

    fun event(event: ProviderEvent) {
        when (event) {
            is ProviderEvent.Usage -> usage = event.usage
            is ProviderEvent.BlockStart -> if (event.kind == AssistantBlockKind.TOOL_CALL) {
                startTool(event.index, event.blockId.orEmpty(), event.name.orEmpty())
            }
            is ProviderEvent.BlockDelta -> append(event.kind, event.index, event.delta)
            is ProviderEvent.BlockEnd -> if (event.content.isNotEmpty()) {
                val previous = blocks[event.kind to event.index]?.toString().orEmpty()
                if (!event.content.startsWith(previous)) throw java.io.IOException("Provider replaced published content")
                append(event.kind, event.index, event.content.removePrefix(previous))
            }
            else -> Unit
        }
    }

    private fun append(kind: AssistantBlockKind, index: Int, text: String) {
        if (text.isEmpty()) return
        if (retained + text.length > 2 * 1024 * 1024) throw java.io.IOException("Provider output exceeds the stream limit")
        retained += text.length
        blocks.getOrPut(kind to index) { StringBuilder() }.append(text)
        streamedKinds += kind
        val delta = when (kind) {
            AssistantBlockKind.TEXT -> JSONObject().put("content", text)
            AssistantBlockKind.THINKING -> JSONObject().put("reasoning_content", text)
            AssistantBlockKind.TOOL_CALL -> JSONObject().put("tool_calls", JSONArray().put(
                JSONObject().put("index", toolIndex(index)).put("function", JSONObject().put("arguments", text)),
            ))
        }
        emit(chunk(delta))
    }

    fun finish(response: ProviderResponse, includeUsage: Boolean) {
        val assistant = response.assistantMessage
        // Providers without delta callbacks still produce the same public response.
        if (AssistantBlockKind.TEXT !in streamedKinds) {
            val content = assistant.opt("content")
            val text = when (content) {
                is String -> content
                is JSONArray -> (0 until content.length()).joinToString("") {
                    content.optJSONObject(it)?.takeIf { part -> part.optString("type") == "text" }?.optString("text").orEmpty()
                }
                else -> ""
            }
            append(AssistantBlockKind.TEXT, -1, text)
        }
        if (AssistantBlockKind.THINKING !in streamedKinds) {
            append(AssistantBlockKind.THINKING, -1, assistant.optString("reasoning_content", ""))
        }
        val calls = assistant.optJSONArray("tool_calls")
        if (calls != null) for (index in 0 until calls.length()) {
            val call = calls.getJSONObject(index)
            val function = call.getJSONObject("function")
            startTool(index, call.optString("id"), function.optString("name"))
            val existing = blocks[AssistantBlockKind.TOOL_CALL to index]?.toString().orEmpty()
            val completed = function.optString("arguments")
            if (!completed.startsWith(existing)) throw java.io.IOException("Provider replaced published tool arguments")
            append(AssistantBlockKind.TOOL_CALL, index, completed.removePrefix(existing))
        }
        emit(chunk(JSONObject(), response.openAiFinishReason()))
        if (includeUsage) usage?.let { current ->
            emit(envelope().put("choices", JSONArray()).put("usage", gatewayUsageJson(current)))
        }
    }

    private val startedTools = mutableSetOf<Int>()

    private fun startTool(sourceIndex: Int, callId: String, name: String) {
        if (!startedTools.add(sourceIndex)) return
        val index = toolIndex(sourceIndex)
        emit(chunk(JSONObject().put("tool_calls", JSONArray().put(JSONObject()
            .put("index", index).put("id", callId).put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", ""))))))
    }

    private fun toolIndex(source: Int): Int = toolIndices.getOrPut(source) {
        if (toolIndices.size >= 256) throw java.io.IOException("Provider emitted too many tools")
        toolIndices.size
    }

    private fun chunk(delta: JSONObject, finish: String? = null) = envelope().put("choices", JSONArray().put(
        JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL),
    ))

    private fun envelope() = JSONObject().put("id", id).put("object", "chat.completion.chunk")
        .put("created", created).put("model", model)
}

internal fun gatewayUsageJson(usage: AgentTokenUsage) = JSONObject()
    .put("prompt_tokens", usage.inputTokens ?: 0).put("completion_tokens", usage.outputTokens ?: 0)
    .put("total_tokens", (usage.inputTokens ?: 0) + (usage.outputTokens ?: 0))

internal fun ProviderResponse.openAiFinishReason(): String = when (stopReason) {
    AssistantStopReason.END_TURN -> "stop"
    AssistantStopReason.TOOL_USE -> "tool_calls"
    AssistantStopReason.OUTPUT_LIMIT -> "length"
    AssistantStopReason.CONTENT_FILTER -> "content_filter"
    AssistantStopReason.UNKNOWN -> "stop"
}
