package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.CustomBody
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject

fun ModelConfig.withCompletionParameters(
    temperature: Double?,
    topP: Double?,
    maxTokens: Int?,
    toolChoice: Any?,
): ModelConfig {
    val overrides = linkedMapOf<String, CustomBody>()
    temperature?.takeIf { !it.isNaN() && !it.isInfinite() }?.let {
        overrides["temperature"] = CustomBody("temperature", JsonPrimitive(it.coerceIn(0.0, 2.0)))
    }
    topP?.takeIf { !it.isNaN() && !it.isInfinite() }?.let {
        overrides["top_p"] = CustomBody("top_p", JsonPrimitive(it.coerceIn(0.0, 1.0)))
    }
    maxTokens?.takeIf { it > 0 }?.let {
        overrides["max_tokens"] = CustomBody("max_tokens", JsonPrimitive(it.coerceIn(1, 32_768)))
    }
    toolChoice?.let { choice ->
        val elem = when (choice) {
            is String -> JsonPrimitive(choice)
            is JSONObject -> runCatching { Json.parseToJsonElement(choice.toString()) }.getOrNull()
            else -> null
        }
        if (elem != null) overrides["tool_choice"] = CustomBody("tool_choice", elem)
    }
    if (overrides.isEmpty()) return this
    val merged = customBody.filterNot { it.key in overrides } + overrides.values
    return copy(customBody = merged)
}
