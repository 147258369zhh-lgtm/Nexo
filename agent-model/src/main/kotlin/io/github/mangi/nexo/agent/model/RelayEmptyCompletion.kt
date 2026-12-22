package io.github.mangi.nexo.agent.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** A narrow relay workaround. Do not infer a refusal from token counts or a missing text field. */
object RelayEmptyCompletion {
    fun appliesTo(
        purpose: ProviderRequestPurpose,
        usesApiKeyAuth: Boolean,
        model: String,
        providerId: String,
        baseUrl: String,
        endpoint: EndpointKind,
    ): Boolean {
        val host = baseUrl.toHttpUrlOrNull()?.host ?: return false
        return purpose == ProviderRequestPurpose.CHAT && usesApiKeyAuth && model == "claude-opus-5-5" &&
            providerId.isNotBlank() && !providerId.startsWith("builtin-") &&
            host !in setOf("api.anthropic.com", "api.openai.com", "chatgpt.com") &&
            endpoint in setOf(EndpointKind.ANTHROPIC_MESSAGES, EndpointKind.RESPONSES)
    }

    @PublishedApi internal fun hasBusinessOutput(event: ProviderEvent): Boolean = when (event) {
        is ProviderEvent.BlockStart -> event.kind == AssistantBlockKind.TOOL_CALL
        is ProviderEvent.BlockDelta -> event.delta.isNotBlank()
        is ProviderEvent.BlockEnd -> event.content.isNotBlank()
        is ProviderEvent.HostedToolStarted, is ProviderEvent.HostedToolFinished -> true
        is ProviderEvent.SearchSuggestions -> event.html.isNotBlank()
        else -> false
    }

    fun deferToThinkingRecovery(
        purpose: ProviderRequestPurpose,
        response: ProviderResponse,
        thinkingRecovery: Boolean,
        observedThinking: Boolean,
    ): Boolean {
        val reasoning = response.assistantMessage.optString("reasoning_content")
        return purpose == ProviderRequestPurpose.CHAT && response.stopReason == AssistantStopReason.END_TURN &&
            (thinkingRecovery || observedThinking || (reasoning.isNotBlank() && reasoning != "null"))
    }

    fun isEmpty(response: ProviderResponse): Boolean {
        if (response.stopReason != AssistantStopReason.END_TURN) return false
        val message = response.assistantMessage
        if (message.optBoolean(PROVIDER_OTHER_RELAY_OUTPUT) || ProviderMediaOutput.hasFiles(message)) return false
        // Unknown output shapes and even malformed tool calls are not safe to replay.
        for (key in listOf("content", "reasoning_content", "tool_calls", "refusal", "stop_details")) {
            val value = message.opt(key)
            if (value != null && value != JSONObject.NULL && when (value) {
                    is String -> value.isNotBlank()
                    is JSONArray -> value.length() > 0
                    else -> true
                }
            ) return false
        }
        val output = ResponsesEphemeralState.outputItems(message) ?: return true
        return (0 until output.length()).all outputItem@{ index ->
            val item = output.optJSONObject(index) ?: return@outputItem false
            if (item.optString("type") != "message" || item.optString("role", "assistant") != "assistant") {
                return@outputItem false
            }
            val parts = item.optJSONArray("content") ?: return@outputItem false
            (0 until parts.length()).all contentPart@{ partIndex ->
                val part = parts.optJSONObject(partIndex) ?: return@contentPart false
                part.optString("type") == "output_text" && part.opt("text") is String &&
                    part.optString("text").isBlank() && (part.optJSONArray("annotations")?.length() ?: 0) == 0
            }
        }
    }
}
