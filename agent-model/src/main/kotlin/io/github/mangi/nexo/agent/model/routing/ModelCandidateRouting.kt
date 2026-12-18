package io.github.mangi.nexo.agent.model.routing

import io.github.zhh_lgtm.nexo.application.api.ModelCandidatePurpose

enum class AgentModelCandidateSource {
    PRIMARY,
    USER_CANDIDATE,
    FALLBACK,
}

data class AgentModelCandidateRouteRequest(
    val purpose: ModelCandidatePurpose = ModelCandidatePurpose.CHAT,
    val estimatedInputTokens: Int,
    val requiredTools: Boolean = false,
    val requiredVision: Boolean = false,
)

/** Minimal capability view keeps provider/runtime configuration types outside this module. */
data class AgentModelCandidateCapabilities(
    val supportsTools: Boolean,
    val supportsImageInput: Boolean,
    val knownContextWindow: Int?,
    val usableInputTokens: Int?,
)

data class AgentModelCandidateRouteOption<Config>(
    val providerId: String,
    val modelId: String,
    val config: Config?,
    val source: AgentModelCandidateSource,
    val authorized: Boolean,
    val enabled: Boolean = true,
    val purpose: ModelCandidatePurpose = ModelCandidatePurpose.ALL,
    val requiredTools: Boolean = false,
    val requiredVision: Boolean = false,
    val minimumContextWindow: Int? = null,
    val priority: Int = 0,
)

data class AgentModelCandidateRejection(
    val providerId: String,
    val modelId: String,
    val source: AgentModelCandidateSource,
    val reason: String,
)

data class AgentModelCandidateRouteDecision<Config>(
    val selected: AgentModelCandidateRouteOption<Config>?,
    val rejections: List<AgentModelCandidateRejection> = emptyList(),
)

/** Pure candidate ordering and capability evaluation for local and remote model routes. */
object AgentModelCandidateSelector {
    fun <Config> select(
        primary: AgentModelCandidateRouteOption<Config>,
        candidates: List<AgentModelCandidateRouteOption<Config>>,
        request: AgentModelCandidateRouteRequest,
        capabilities: (Config) -> AgentModelCandidateCapabilities?,
    ): AgentModelCandidateRouteDecision<Config> {
        val ordered = buildList {
            add(primary)
            addAll(candidates.sortedWith(
                compareBy<AgentModelCandidateRouteOption<Config>> { sourceOrder(it.source) }
                    .thenBy { it.priority }
                    .thenBy { it.providerId }
                    .thenBy { it.modelId },
            ))
        }.distinctBy { it.providerId to it.modelId }

        val rejections = mutableListOf<AgentModelCandidateRejection>()
        for (candidate in ordered) {
            val rejection = rejection(candidate, request, capabilities)
            if (rejection == null) return AgentModelCandidateRouteDecision(candidate, rejections)
            rejections += AgentModelCandidateRejection(
                providerId = candidate.providerId,
                modelId = candidate.modelId,
                source = candidate.source,
                reason = rejection,
            )
        }
        return AgentModelCandidateRouteDecision(null, rejections)
    }

    /** Array order is authoritative. Dedicated bindings, if any, precede the shared order. */
    fun <Config> eligibleInOrder(
        options: List<AgentModelCandidateRouteOption<Config>>,
        request: AgentModelCandidateRouteRequest,
        capabilities: (Config) -> AgentModelCandidateCapabilities?,
        configIdentity: (Config) -> Any?,
    ): List<AgentModelCandidateRouteOption<Config>> = options
        .filter { rejection(it, request, capabilities) == null }
        .distinctBy { it.config?.let(configIdentity) }

    fun <Config> selectInOrder(
        options: List<AgentModelCandidateRouteOption<Config>>,
        request: AgentModelCandidateRouteRequest,
        capabilities: (Config) -> AgentModelCandidateCapabilities?,
    ): AgentModelCandidateRouteDecision<Config> {
        val rejected = mutableListOf<AgentModelCandidateRejection>()
        for (option in options) {
            val reason = rejection(option, request, capabilities)
                ?: return AgentModelCandidateRouteDecision(option, rejected)
            rejected += AgentModelCandidateRejection(option.providerId, option.modelId, option.source, reason)
        }
        return AgentModelCandidateRouteDecision(null, rejected)
    }

    fun capabilityRejection(
        capabilities: AgentModelCandidateCapabilities?,
        request: AgentModelCandidateRouteRequest,
        minimumContextWindow: Int? = null,
    ): String? {
        val resolved = capabilities ?: return "unavailable"
        if (request.requiredTools && !resolved.supportsTools) return "tools_required"
        if (request.requiredVision && !resolved.supportsImageInput) return "vision_required"
        val window = resolved.knownContextWindow
        if (minimumContextWindow != null && (window == null || window < minimumContextWindow)) {
            return "context_window_below_minimum"
        }
        if (window != null && request.estimatedInputTokens > (resolved.usableInputTokens ?: 0)) {
            return "input_exceeds_context"
        }
        return null
    }

    private fun <Config> rejection(
        candidate: AgentModelCandidateRouteOption<Config>,
        request: AgentModelCandidateRouteRequest,
        capabilities: (Config) -> AgentModelCandidateCapabilities?,
    ): String? {
        if (!candidate.enabled) return "disabled"
        if (!candidate.authorized) return "unauthorized"
        val config = candidate.config ?: return "unavailable"
        if (request.purpose != ModelCandidatePurpose.ALL &&
            candidate.purpose !in setOf(ModelCandidatePurpose.ALL, request.purpose)
        ) return "purpose_mismatch"
        return capabilityRejection(
            capabilities(config),
            request.copy(
                requiredTools = request.requiredTools || candidate.requiredTools,
                requiredVision = request.requiredVision || candidate.requiredVision,
            ),
            candidate.minimumContextWindow,
        )
    }

    private fun sourceOrder(source: AgentModelCandidateSource): Int = when (source) {
        AgentModelCandidateSource.PRIMARY -> 0
        AgentModelCandidateSource.USER_CANDIDATE -> 1
        AgentModelCandidateSource.FALLBACK -> 2
    }
}
