package io.github.mangi.nexo.data.model

import kotlinx.serialization.Serializable

@Serializable
data class Model(
    val id: String,
    val modelId: String,
    val displayName: String,
    val ownedBy: String? = null,
    val isEnabled: Boolean = true,
    val isBuiltIn: Boolean = false,
    val sortOrder: Int = 0,
    /** Catalog-advertised context window or input-token ceiling, not a runtime estimate. */
    val contextWindow: Int? = null,
    /** Explicitly configured window. Null tracks the automatic catalog value. */
    val contextWindowOverride: Int? = null,
    val inputModalities: List<String> = listOf(TEXT_MODALITY),
    val outputModalities: List<String> = listOf(TEXT_MODALITY),
    val attachment: Boolean? = null,
    val toolCall: Boolean? = null,
    val tryUnknownCapabilities: Boolean = false,
    val reasoning: Boolean? = null,
    val reasoningCapabilities: ModelReasoningCapabilities? = null,
    val reasoningOverride: Boolean? = null,
    val reasoningCapabilitiesOverride: ModelReasoningCapabilities? = null,
    val structuredOutput: Boolean? = null,
    val supportsTemperature: Boolean? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    val source: ModelSource = ModelSource.MANUAL,
    val createdAt: Long = System.currentTimeMillis(),
    val supportsImageEditing: Boolean? = null,
    val upstreamProviderName: String? = null,
    val upstreamAccountCount: Int? = null,
    val upstreamAccountPins: List<String> = emptyList(),
) {
    /** Normalized upstream vendor identifier for multi-provider gateways (e.g. workbuddy, trae-cn, qoder, codex). */
    val effectiveUpstreamProviderId: String?
        get() = ownedBy?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != "magpie" }
            ?: modelId.substringBefore('/', "").substringBefore('@').trim().lowercase()
                .takeIf { it.isNotBlank() && modelId.contains('/') }

    /** Human-readable upstream provider label for gateway routes (e.g. WorkBuddy 国内 · 主号, TRAE CN, Qoder). */
    fun upstreamDisplayLabel(): String? {
        upstreamProviderName?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        val baseVendor = formatUpstreamProviderName(effectiveUpstreamProviderId) ?: return null
        if (modelId.contains('/')) {
            val prefix = modelId.substringBefore('/')
            if ('@' in prefix) {
                val rawPin = prefix.substringAfter('@').replace("%2F", "/").trim()
                if (rawPin.isNotBlank()) {
                    val shortPin = if (rawPin.length > 14) "${rawPin.take(6)}…${rawPin.takeLast(4)}" else rawPin
                    return "$baseVendor · $shortPin"
                }
            }
        }
        return baseVendor
    }

    /**
     * Source label for external OpenAI-compatible relays / standalone Magpie whose wire `modelId`
     * carries a vendor prefix like `workbuddy/deepseek-v4.1` or `anthropic/claude-sonnet-4`.
     */
    fun externalRelayUpstreamLabel(providerName: String): String? {
        if (!modelId.contains('/')) return null
        val prefix = modelId.substringBefore('/').substringBefore('@').trim()
        val label = formatUpstreamProviderName(prefix) ?: return null
        val normalizedProvider = providerName.trim()
        if (normalizedProvider.isNotBlank() && (
                label.equals(normalizedProvider, ignoreCase = true) ||
                    normalizedProvider.contains(label, ignoreCase = true) ||
                    normalizedProvider.contains(prefix, ignoreCase = true)
            )
        ) {
            return null
        }
        return label
    }

    val upstreamContextWindow: Int?
        get() = contextWindow?.takeIf { it > 0 }

    /** The known runtime window. User's explicit global override always takes precedence over catalog/inferred values. */
    val effectiveContextWindow: Int?
        get() = contextWindowOverride?.takeIf { it > 0 } ?: upstreamContextWindow

    val effectiveReasoning: Boolean?
        get() = reasoningOverride ?: reasoning

    val effectiveReasoningCapabilities: ModelReasoningCapabilities?
        get() = when (reasoningOverride) {
            false -> null
            true -> reasoningCapabilitiesOverride ?: ModelReasoningCapabilities()
            null -> reasoningCapabilities
        }

    val supportsVision: Boolean
        get() = attachment ?: (inputModalities.any { it.equals(IMAGE_MODALITY, ignoreCase = true) } || tryUnknownCapabilities && isChatModel())

    internal val toolMode: ModelToolMode
        get() = when (toolCall) {
            true -> ModelToolMode.SUPPORTED
            false -> ModelToolMode.DISABLED
            null -> if (tryUnknownCapabilities && catalogAcceptsChat()) ModelToolMode.AUTO_TRY else ModelToolMode.UNKNOWN
        }

    val supportsTools: Boolean
        get() = toolMode == ModelToolMode.SUPPORTED || toolMode == ModelToolMode.AUTO_TRY

    val supportsReasoning: Boolean
        get() = effectiveReasoning == true

    companion object {
        const val TEXT_MODALITY = "text"
        const val IMAGE_MODALITY = "image"

        fun formatUpstreamProviderName(raw: String?): String? {
            val id = raw?.trim()?.lowercase().orEmpty()
            if (id.isBlank() || id == "magpie" || id == "system" || id == "openai-compatible") return null
            return when (id) {
                "workbuddy" -> "WorkBuddy 国内"
                "workbuddy-ai" -> "WorkBuddy 国际"
                "trae-cn" -> "TRAE CN"
                "trae" -> "TRAE"
                "qoder-cn" -> "Qoder 国内"
                "qoder" -> "Qoder"
                "qwenwork" -> "千问办公"
                "mimo-app", "mimo" -> "小米 MiMo"
                "zcode" -> "智谱 ZCode"
                "codex" -> "Codex"
                "claude" -> "Claude"
                "gemini" -> "Gemini"
                "copilot" -> "Copilot"
                "antigravity" -> "Antigravity"
                "kimi" -> "Kimi"
                "kiro" -> "Kiro"
                "qwen" -> "Qwen"
                "deepseek" -> "DeepSeek"
                "minimax" -> "MiniMax"
                "zhipu", "glm" -> "智谱"
                "moonshot" -> "Moonshot"
                "openrouter" -> "OpenRouter"
                "cursor" -> "Cursor"
                "windsurf" -> "Windsurf"
                "codebuddy" -> "CodeBuddy"
                "iflow" -> "iFlow"
                "stepfun" -> "阶跃星辰"
                else -> raw?.trim()?.takeIf { it.isNotBlank() }
            }
        }
    }
}

internal enum class ModelToolMode { SUPPORTED, AUTO_TRY, DISABLED, UNKNOWN }

@Serializable
enum class ModelSource {
    MANUAL,
    REMOTE,
    CATALOG,
    LOCAL,
}
