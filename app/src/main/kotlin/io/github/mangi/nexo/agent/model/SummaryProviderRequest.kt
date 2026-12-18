package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentMetricScope
import io.github.mangi.nexo.data.model.ReasoningEffort
import org.json.JSONArray

internal fun AgentContextSummarizer(
    config: ModelConfig,
    provider: AgentProviderClient,
    controller: AgentRunController,
    roleplay: Boolean,
    metricsScope: AgentMetricScope? = null,
    summaryTargetContextWindow: Int? = config.knownContextWindow,
    compactionHookText: String = "",
): AgentContextSummarizer {
    val summaryConfig = buildSummaryRequestConfig(config)
    return AgentContextSummarizer(
        ContextBudgetPolicy.forCompaction(config.knownContextWindow), config.knownContextWindow,
        summaryTargetContextWindow, roleplay, compactionHookText, controller::throwIfCancelled,
    ) {
        // A chunk has its own metric child. Concurrent chunks must never share a finish event.
        val metric = metricsScope?.child("compaction", summaryConfig)
        object : AgentContextSummarizer.Request {
            override suspend fun complete(
                messages: JSONArray,
                outputLimit: Int,
                attempt: Int,
                maxAttempts: Int,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                metric?.accept(AgentEvent.RoundStarted(attempt, maxAttempts))
                metric?.accept(AgentEvent.ProviderRequestStarted(attempt))
                return BudgetedAgentProvider.wrap(provider).completeSuspend(
                    ProviderRequest(
                        summaryConfig, messages, JSONArray(),
                        purpose = ProviderRequestPurpose.COMPACTION,
                        contextOutputTokenCeiling = outputLimit,
                    ),
                    controller,
                ) { event ->
                    when (event) {
                        is ProviderEvent.Usage -> metric?.accept(AgentEvent.UsageReceived(attempt, event.usage))
                        is ProviderEvent.ResponseHeaders -> metric?.accept(AgentEvent.ProviderResponseStarted(attempt, event.httpCode))
                        else -> Unit
                    }
                    onEvent(event)
                }
            }

            override fun finish(success: Boolean) {
                if (success) metric?.finish(true) else metric?.finish(false, controller.isCancelled)
            }
        }
    }
}

private fun buildSummaryRequestConfig(config: ModelConfig): ModelConfig {
    val disableThinking = config.reasoningCapabilities?.mandatory != true
    return config.copy(
        supportsTools = false,
        hostedWebSearchEnabled = false,
        thinkingEnabled = if (disableThinking) false else config.thinkingEnabled,
        reasoningEffort = if (disableThinking) ReasoningEffort.OFF else config.reasoningEffort,
    )
}
