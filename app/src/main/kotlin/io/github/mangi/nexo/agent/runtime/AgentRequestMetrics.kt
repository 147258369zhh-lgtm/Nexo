package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentMetricRequest
import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import io.github.zhh_lgtm.nexo.metrics.MetricRequestLedger
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection

internal fun toMetricUsage(value: AgentTokenUsage): AgentRequestUsage {
    val billing = AgentBillingTokens.from(value)
    return AgentRequestUsage(
        inputTokens = value.inputTokens?.takeIf { it >= 0 }?.toLong(),
        outputTokens = value.outputTokens?.takeIf { it >= 0 }?.toLong(),
        reasoningTokens = value.reasoningTokens?.takeIf { it >= 0 }?.toLong(),
        cachedTokens = value.cachedTokens?.takeIf { it >= 0 }?.toLong(),
        contextTokens = value.contextTokens?.takeIf { it >= 0 },
        uncachedInputTokens = billing.uncachedInput,
        cacheReadTokens = billing.cacheRead,
        cacheWriteTokens = billing.cacheWrite,
        billableOutputTokens = billing.output,
    )
}

/** Maps Runtime events and model facts onto the metrics module's request ledger. */
internal class AgentRequestLedger(
    scopeId: String,
    private val wallClock: () -> Long,
    private val elapsed: () -> Long,
) {
    private val ledger = MetricRequestLedger(scopeId, wallClock, elapsed)
    private val rawUsageByRound = mutableMapOf<Int, AgentTokenUsage>()

    fun accept(
        event: AgentEvent,
        model: ModelConfig,
        modelPrice: AgentTokenPrice?,
        priceCaptured: Boolean,
    ): Boolean = when (event) {
        is AgentEvent.ProviderRequestStarted -> {
            if (ledger.start(
                    round = event.round,
                    providerId = model.providerId,
                    modelId = model.model,
                    name = model.modelDisplayName.ifBlank { model.model },
                    price = modelPrice,
                    priceCaptured = priceCaptured,
                )) {
                rawUsageByRound[event.round] = AgentTokenUsage()
            }
            true
        }
        is AgentEvent.ProviderResponseStarted -> ledger.responseStarted(
            round = event.round,
            httpCode = event.httpCode,
            upstreamRouteLabel = event.formatUpstreamRouteLabel(),
            gatewayProviderId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
        )
        is AgentEvent.AssistantBlockDelta -> if (
            event.kind == AgentEvent.AssistantBlockKind.TEXT && event.deltaChars > 0
        ) {
            ledger.firstText(event.round)
        } else {
            false
        }
        is AgentEvent.AssistantReceived -> ledger.assistantReceived(event.round)
        is AgentEvent.ModelRetryScheduled -> ledger.retryScheduled(
            round = event.round,
            attempt = event.attempt,
            reasonCode = event.reasonCode,
        )
        is AgentEvent.UsageReceived -> {
            val previous = rawUsageByRound[event.round]
            if (previous == null) {
                false
            } else {
                val merged = previous.mergeCumulative(event.usage)
                rawUsageByRound[event.round] = merged
                ledger.usage(event.round, toMetricUsage(merged), merged.localRuntime)
            }
        }
        is AgentEvent.RunFailed -> ledger.runFailed()
        else -> false
    }

    fun finish(ok: Boolean, cancelled: Boolean, interrupted: Boolean = false): Boolean =
        ledger.finish(ok, cancelled, interrupted)

    fun snapshot(): List<AgentMetricRequest> = ledger.snapshot()

    companion object {
        const val MAX_REQUESTS_PER_SCOPE = MetricRequestLedger.MAX_REQUESTS_PER_SCOPE
    }
}
