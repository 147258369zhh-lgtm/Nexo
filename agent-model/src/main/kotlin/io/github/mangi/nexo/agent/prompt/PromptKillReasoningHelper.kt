package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.ReasoningEffort
import org.json.JSONObject

/**
 * Module-level reasoning killer: forces [ReasoningEffort.OFF] and strips the 9 thinking/reasoning
 * JSON keys from both `extraBodyJson` and `customBody` when `killReasoning` is enabled.
 */
object PromptKillReasoningHelper {
    private val REASONING_PAYLOAD_KEYS: Set<String> = setOf(
        "thinking",
        "thinking_budget",
        "thinking_level",
        "thinking_summaries",
        "enable_thinking",
        "reasoning",
        "reasoning_effort",
        "reasoning_budget",
        "reasoning_max_tokens",
    )

    fun applyKillReasoning(
        config: ModelConfig,
        compat: PromptProtocolCompat,
    ): ModelConfig {
        if (!compat.killReasoning) return config
        val cleanedExtra = stripReasoningJson(config.extraBodyJson)
        val cleanedCustom = config.customBody.filterNot { field ->
            val key = field.key.trim().lowercase()
            key in REASONING_PAYLOAD_KEYS || key == "thinkingconfig" || key == "thinking_config"
        }
        return config.copy(
            thinkingEnabled = false,
            reasoningEffort = ReasoningEffort.OFF,
            reasoningCapabilities = config.reasoningCapabilities?.copy(mandatory = false),
            extraBodyJson = cleanedExtra,
            customBody = cleanedCustom,
        )
    }

    internal fun stripReasoningJson(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull() ?: return rawJson
        val keys = parsed.keys().asSequence().toList()
        for (key in keys) {
            val lower = key.lowercase()
            if (lower in REASONING_PAYLOAD_KEYS || lower == "thinkingconfig" || lower == "thinking_config") {
                parsed.remove(key)
            }
        }
        parsed.optJSONObject("generationConfig")?.let { gen ->
            gen.remove("thinkingConfig")
            gen.remove("thinking_config")
        }
        return if (parsed.length() == 0) "" else parsed.toString()
    }
}
