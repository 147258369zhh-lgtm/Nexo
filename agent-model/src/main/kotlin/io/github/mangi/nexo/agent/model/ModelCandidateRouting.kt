package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateCapabilities
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRouteOption
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateSelector
import io.github.mangi.nexo.agent.model.routing.AgentModelCandidateSource

typealias ModelCandidateSource = AgentModelCandidateSource
typealias ModelCandidateRouteRequest = AgentModelCandidateRouteRequest
typealias ModelCandidateRouteOption = AgentModelCandidateRouteOption<ModelConfig>
typealias ModelCandidateRejection = io.github.mangi.nexo.agent.model.routing.AgentModelCandidateRejection
typealias ModelCandidateRouteDecision = AgentModelCandidateRouteDecision<ModelConfig>

/** Project the configured model and live context budget onto the ordered routing policy. */
object ModelCandidateSelector {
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
