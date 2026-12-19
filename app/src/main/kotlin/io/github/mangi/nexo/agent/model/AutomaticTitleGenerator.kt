package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentEvent

/** Binds the application provider and metric sink to the isolated title request. */
internal class AutomaticTitleGenerator(
    providerFor: (ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    timeoutMs: Long = TIMEOUT_MS,
) : ModelTitleGeneration<AgentRunController>(
    providerFor, { AgentRunController() }, timeoutMs,
    recordUsage = { config, usage, elapsedMs, succeeded ->
        AgentRunMetricsStore.recordUtilityModelUsage(
            prices = ::AgentTokenPriceStore,
            operation = "title_generation",
            providerId = config.providerId,
            modelId = config.model,
            modelName = config.modelDisplayName.ifBlank { config.model },
            usage = usage,
            durationMs = elapsedMs,
            succeeded = succeeded,
        )
    },
) {
    companion object {
        const val TIMEOUT_MS = ModelTitleGeneration.TIMEOUT_MS
        const val MAX_TITLE_CHARS = ModelTitleGeneration.MAX_TITLE_CHARS
        fun sanitize(raw: String): String? = ModelTitleGeneration.sanitize(raw)

        // The runtime can switch to a different provider. Do not relay that provider's reply
        // back to the original provider as part of optional title enrichment.
        fun isModelFallback(event: AgentEvent): Boolean =
            event is AgentEvent.ModelRetryScheduled && event.reasonCode.startsWith("fallback_")
    }
}
