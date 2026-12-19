package io.github.mangi.nexo.agent.runtime

import android.content.SharedPreferences
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.config.NexoPreferenceKeys
import io.github.mangi.nexo.data.model.ReasoningEffort
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.json.JSONObject

/** Runtime 自己裁决可选能力，不能把入口进程提交的布尔值当作授权。 */
object AgentRuntimePolicy {
    data class Permissions(
        val terminalTools: Boolean,
        val browserTools: Boolean,
        val deviceDirectTools: Boolean = false,
        val deviceSensitiveReadTools: Boolean = false,
        val deviceSensitiveActionTools: Boolean = false,
        val thinking: Boolean,
        val autoCompaction: Boolean = NexoPreferenceKeys.BOOLEAN_DEFAULTS.getValue(NexoPreferenceKeys.AGENT_AUTO_COMPACTION_ENABLED),
        val subagentTools: Boolean = NexoPreferenceKeys.BOOLEAN_DEFAULTS.getValue(NexoPreferenceKeys.AGENT_SUBAGENT_ENABLED),
        val virtualDisplay: Boolean = NexoPreferenceKeys.BOOLEAN_DEFAULTS.getValue(NexoPreferenceKeys.AGENT_VIRTUAL_DISPLAY_ENABLED),
    )

    fun permissions(preferences: SharedPreferences?): Permissions =
        Permissions(
            terminalTools = preferences.allowed(NexoPreferenceKeys.AGENT_TERMINAL_TOOLS),
            browserTools = preferences.allowed(NexoPreferenceKeys.AGENT_BROWSER_TOOLS),
            deviceDirectTools = preferences.allowed(NexoPreferenceKeys.AGENT_DEVICE_DIRECT_TOOLS),
            deviceSensitiveReadTools =
                preferences.allowed(NexoPreferenceKeys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
            deviceSensitiveActionTools =
                preferences.allowed(NexoPreferenceKeys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
            thinking = preferences.allowed(NexoPreferenceKeys.AGENT_THINKING_ENABLED),
            autoCompaction = preferences.allowed(NexoPreferenceKeys.AGENT_AUTO_COMPACTION_ENABLED),
            subagentTools = preferences.allowed(NexoPreferenceKeys.AGENT_SUBAGENT_ENABLED),
            virtualDisplay = preferences.allowed(NexoPreferenceKeys.AGENT_VIRTUAL_DISPLAY_ENABLED),
        )

    fun constrain(
        config: ModelConfig,
        permissions: Permissions,
    ): ModelConfig {
        val requestedEffort = config.effectiveReasoningEffort
        val effectiveEffort = if (permissions.thinking) requestedEffort else ReasoningEffort.OFF
        val thinkingEnabled = effectiveEffort.enablesReasoning
        val constrained = config.copy(
            terminalTools = config.terminalTools && permissions.terminalTools,
            browserTools = config.browserTools && permissions.browserTools,
            deviceDirectTools = config.deviceDirectTools && permissions.deviceDirectTools,
            deviceSensitiveReadTools =
                config.deviceSensitiveReadTools && permissions.deviceSensitiveReadTools,
            deviceSensitiveActionTools =
                config.deviceSensitiveActionTools && permissions.deviceSensitiveActionTools,
            thinkingEnabled = thinkingEnabled,
            reasoningEffort = effectiveEffort,
            autoCompactionEnabled = config.autoCompactionEnabled && permissions.autoCompaction,
            subagentTools = config.subagentTools && permissions.subagentTools,
        )
        if (thinkingEnabled) return constrained
        return constrained.copy(
            extraBodyJson = stripThinkingOverrides(constrained.extraBodyJson),
            customBody = constrained.customBody.mapNotNull { body ->
                if (body.key.isThinkingKey()) return@mapNotNull null
                body.copy(value = body.value.stripThinkingOverrides())
            },
        )
    }

    private fun SharedPreferences?.allowed(key: String): Boolean {
        val default = NexoPreferenceKeys.BOOLEAN_DEFAULTS[key] ?: false
        // Runtime can be created by Android before the UI has materialized the local
        // preference file (for example after a force-stop or a direct service bind).
        // A missing preference store means "use the product default", not "remove every
        // tool from the model schema".  The execution layer still rechecks each capability.
        if (this == null) return default
        return runCatching { getBoolean(key, default) }.getOrDefault(false)
    }

    private fun stripThinkingOverrides(raw: String): String {
        if (raw.isBlank()) return raw
        return runCatching {
            JSONObject(raw).also { it.stripThinkingOverrides() }.toString()
        }.getOrDefault(raw)
    }

    private fun JSONObject.stripThinkingOverrides() {
        val keys = keys().asSequence().toList()
        keys.forEach { key ->
            if (key.isThinkingKey()) {
                remove(key)
                return@forEach
            }
            stripNestedOverrides(opt(key))
        }
    }

    private fun stripNestedOverrides(value: Any?) {
        when (value) {
            is JSONObject -> value.stripThinkingOverrides()
            is org.json.JSONArray -> {
                for (index in 0 until value.length()) stripNestedOverrides(value.opt(index))
            }
        }
    }

    private fun JsonElement.stripThinkingOverrides(): JsonElement =
        when (this) {
            is JsonObject -> JsonObject(
                entries
                    .filterNot { (key, _) -> key.isThinkingKey() }
                    .associate { (key, value) -> key to value.stripThinkingOverrides() }
            )
            is JsonArray -> JsonArray(map { it.stripThinkingOverrides() })
            else -> this
        }

    private fun String.isThinkingKey(): Boolean =
        lowercase().replace('-', '_') in THINKING_OVERRIDE_KEYS

    private val THINKING_OVERRIDE_KEYS = setOf(
        "thinking",
        "thinking_budget",
        "thinking_level",
        "thinking_summaries",
        "reasoning",
        "reasoning_effort",
        "reasoning_budget",
        "reasoning_max_tokens",
        "enable_thinking",
    )
}
