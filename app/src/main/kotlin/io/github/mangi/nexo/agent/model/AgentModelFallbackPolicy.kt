package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.RunDataBoundary

internal data class ModelFallbackDecision(
    val useFallback: Boolean,
    val reason: String,
    val preserveTools: Boolean,
)

/** Decides when an optional small/local model may help; it never silently changes providers. */
internal object AgentModelFallbackPolicy {
    fun decide(
        kind: ModelFailureKind,
        fallbackConfigured: Boolean,
        userEnabled: Boolean,
        canRestart: Boolean = true,
        isChat: Boolean = true,
    ): ModelFallbackDecision {
        if (!fallbackConfigured || !userEnabled) return ModelFallbackDecision(false, "fallback_disabled", false)
        if (!isChat) return ModelFallbackDecision(false, "operation_requires_selected_model", false)
        if (!canRestart) return ModelFallbackDecision(false, "primary_run_has_progress", false)
        return when (kind) {
            ModelFailureKind.NETWORK, ModelFailureKind.RATE_LIMIT, ModelFailureKind.SERVER ->
                ModelFallbackDecision(true, kind.name.lowercase(), preserveTools = false)
            ModelFailureKind.AUTHENTICATION, ModelFailureKind.INVALID_REQUEST, ModelFailureKind.UNKNOWN ->
                ModelFallbackDecision(false, "configuration_requires_user_action", false)
        }
    }

    fun canTryNextOrderedModel(cause: Throwable?): Boolean = OrderedModelFallback.canTryNext(cause)

    /**
     * Under §1.4, PRIVATE_READ_ONLY tool results are allowed to continue on the user's configured
     * cloud models (including ordered alternate cloud models) unless explicit on-device-only mode is set.
     */
    fun allowsAutomaticAlternate(
        boundary: RunDataBoundary,
        history: List<ConversationMessage>,
        onDeviceOnly: Boolean = false,
    ): Boolean {
        if (onDeviceOnly) return false
        return true
    }

    fun classify(cause: Throwable?): ModelFailureKind = OrderedModelFallback.classify(cause)

    fun constrainConfig(primary: ModelConfig, fallback: ModelConfig): ModelConfig {
        val window = listOfNotNull(primary.knownContextWindow, fallback.knownContextWindow).minOrNull()
        return fallback.copy(
            contextWindow = window,
            terminalTools = false,
            browserTools = false,
            deviceDirectTools = false,
            deviceSensitiveReadTools = false,
            deviceSensitiveActionTools = false,
            subagentTools = false,
            hostedWebSearchEnabled = false,
            supportsSearchSuggestions = false,
            autoCompactionEnabled = false,
            extraBodyJson = "",
            customBody = emptyList(),
            systemPrompt = primary.systemPrompt.trim() +
                "\n\nThis is a backup model run because the primary model was temporarily unavailable. " +
                "State this clearly. You can only provide a text answer; do not claim to execute tools or device actions.",
        )
    }
}

/** Restarting the original request is safe only before any output, tool, steering or compaction. */
internal class ModelFallbackProgress {
    val state = OrderedModelFallback.Progress()
    val canRestart: Boolean get() = state.canRestart
    val lastRound: Int get() = state.lastRound

    fun accept(event: AgentEvent) {
        when (event) {
            is AgentEvent.RoundStarted -> state.roundStarted(event.round)
            is AgentEvent.AssistantBlockDelta -> state.observeContent(event.deltaChars)
            is AgentEvent.AssistantBlockEnd -> state.observeContent(event.contentChars)
            is AgentEvent.AssistantReceived,
            is AgentEvent.ToolStarted, is AgentEvent.ToolFinished,
            is AgentEvent.HostedToolStarted, is AgentEvent.HostedToolFinished,
            is AgentEvent.UserSupplementReceived, is AgentEvent.ContextCompaction,
            is AgentEvent.SearchSuggestions, is AgentEvent.SubagentProgress -> state.commitProgress()
            else -> Unit
        }
    }
}
