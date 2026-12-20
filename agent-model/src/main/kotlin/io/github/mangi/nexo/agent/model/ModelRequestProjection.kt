package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object ModelRequestProjection {
    private val privateFields = setOf(
        "reasoning_content", "reasoning", "reasoning_details", "thinking", "signature",
        "thoughtSignature", "thought_signature", "encrypted_content",
        "_nexo_anthropic_content_blocks", "_nexo_responses_output_items",
        "_nexo_vertex_parts", "_nexo_gemini_steps", "_nexo_gemini_run_start",
        "_nexo_gemini_pending_suggestions",
    )

    fun alternate(request: ProviderRequest, next: ModelConfig): ProviderRequest {
        val original = request.config
        val config = next.copy(
            systemPrompt = original.systemPrompt,
            contextWindow = listOfNotNull(original.knownContextWindow, next.knownContextWindow).minOrNull(),
            hostedWebSearchEnabled = original.hostedWebSearchEnabled && next.hostedWebSearchEnabled,
            supportsTools = original.supportsTools && next.supportsTools,
        )
        val messages = JSONArray(request.messages.toString())
        for (i in 0 until messages.length()) {
            val message = messages.optJSONObject(i) ?: continue
            scrub(message)
            val calls = message.optJSONArray("tool_calls")
            if (calls != null) for (j in 0 until calls.length()) calls.optJSONObject(j)?.let(::scrub)
            val parts = message.optJSONArray("content") ?: continue
            val clean = JSONArray()
            for (j in 0 until parts.length()) {
                val part = parts.optJSONObject(j)
                if (part == null) {
                    clean.put(parts.get(j))
                    continue
                }
                val type = part.optString("type")
                if (type in setOf("thinking", "redacted_thinking", "reasoning") || part.optBoolean("thought")) continue
                if (!next.supportsImageInput && (type in setOf("image_url", "input_image", "image") ||
                        part.has("inlineData") || part.has("image_url"))) {
                    clean.put(JSONObject().put("type", "text").put("text", "[图片已省略，当前模型不支持视觉输入]"))
                } else {
                    scrub(part)
                    clean.put(part)
                }
            }
            message.put("content", clean)
        }
        return request.copy(config = config, messages = messages, retryWithAnthropicAdaptiveThinking = false)
    }

    private fun scrub(value: JSONObject) {
        privateFields.forEach(value::remove)
        value.optJSONObject("extra_content")?.optJSONObject("google")?.let { google ->
            google.remove("thought_signature")
            google.remove("thoughtSignature")
        }
    }

    fun isEmpty(response: ProviderResponse): Boolean {
        if (response.stopReason !in setOf(AssistantStopReason.END_TURN, AssistantStopReason.UNKNOWN)) return false
        val source = response.assistantMessage
        val body = JSONObject()
        source.keys().forEach { key -> if (key != "reasoning_content") body.put(key, source.get(key)) }
        if (body.optString("finish_reason").isBlank()) body.put("finish_reason", "stop")
        return RelayEmptyCompletion.isEmpty(ProviderResponse(body))
    }
}
