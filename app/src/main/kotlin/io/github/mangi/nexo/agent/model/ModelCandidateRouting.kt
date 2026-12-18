package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateCapabilities
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRouteOption
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateSelector
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateSource

internal typealias ModelCandidateSource = AgentModelCandidateSource
internal typealias ModelCandidateRouteRequest = AgentModelCandidateRouteRequest
internal typealias ModelCandidateRouteOption = AgentModelCandidateRouteOption<ModelConfig>
internal typealias ModelCandidateRejection = io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRejection
internal typealias ModelCandidateRouteDecision = AgentModelCandidateRouteDecision<ModelConfig>

/** App adapter keeps provider configuration details and context-budget settings out of the module. */
internal object ModelCandidateSelector {
    fun select(
        primary: ModelCandidateRouteOption,
        candidates: List<ModelCandidateRouteOption>,
        request: ModelCandidateRouteRequest,
    ): ModelCandidateRouteDecision = AgentModelCandidateSelector.select(
        primary,
        candidates,
        request,
        ::capabilities,
    )

    fun eligibleInOrder(
        options: List<ModelCandidateRouteOption>,
        request: ModelCandidateRouteRequest,
    ): List<ModelCandidateRouteOption> = AgentModelCandidateSelector.eligibleInOrder(
        options,
        request,
        ::capabilities,
        configIdentity = { Triple(it.providerId, it.baseUrl, it.model) },
    )

    fun selectInOrder(
        options: List<ModelCandidateRouteOption>,
        request: ModelCandidateRouteRequest,
    ): ModelCandidateRouteDecision = AgentModelCandidateSelector.selectInOrder(
        options,
        request,
        ::capabilities,
    )

    fun capabilityRejection(
        config: ModelConfig?,
        request: ModelCandidateRouteRequest,
        minimumContextWindow: Int? = null,
    ): String? = AgentModelCandidateSelector.capabilityRejection(
        config?.let(::capabilities),
        request,
        minimumContextWindow,
    )

    private fun capabilities(config: ModelConfig) = AgentModelCandidateCapabilities(
        supportsTools = config.supportsTools,
        supportsImageInput = config.supportsImageInput,
        knownContextWindow = config.knownContextWindow,
        usableInputTokens = config.knownContextWindow?.let(ContextBudgetPolicy::of)?.usableInputTokens,
    )
}
