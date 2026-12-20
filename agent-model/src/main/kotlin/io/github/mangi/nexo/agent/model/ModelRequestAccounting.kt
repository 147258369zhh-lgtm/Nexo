package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.RunModelBudgetPort
import io.github.mangi.nexo.agent.runtime.mergeCumulative
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException

/** One reservation and one receipt per physical send, even when the upstream drops the stream. */
inline fun accountModelRequest(
    request: ProviderRequest,
    budget: RunModelBudgetPort?,
    local: Boolean,
    noinline onEvent: (ProviderEvent) -> Unit,
    send: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
): ProviderResponse {
    val ledger = AttemptAccounting(request, budget, local, onEvent)
    var response: ProviderResponse? = null
    var failure: Throwable? = null
    try {
        return send(ledger.bounded, ledger::event).also { response = it }
    } catch (thrown: Throwable) {
        failure = thrown
        throw thrown
    } finally {
        try {
            ledger.finish(response)
        } catch (settlement: Throwable) {
            if (failure is CancellationException || failure is RunStopSignal) failure.addSuppressed(settlement)
            else throw settlement
        }
    }
}

@PublishedApi
internal class AttemptAccounting(
    private val request: ProviderRequest,
    private val budget: RunModelBudgetPort?,
    private val local: Boolean,
    private val emit: (ProviderEvent) -> Unit,
) {
    private var ticket = budget?.reserve(request, local)
    val bounded = if (budget == null) request else request.copy(
        budgetOutputTokenCeiling = listOfNotNull(request.budgetOutputTokenCeiling, ticket?.outputTokenCeiling).minOrNull(),
    )
    private var usage = AgentTokenUsage()
    private var started = false
    private var open = true
    private var outputBytes = 0L

    fun event(event: ProviderEvent) {
        if (event == ProviderEvent.RequestStarted) {
            if (started) {
                finish(null)
                ticket = budget?.reserve(request, local)
                open = true
                usage = AgentTokenUsage()
                outputBytes = 0
            }
            started = true
        }
        if (event is ProviderEvent.Usage) usage = usage.mergeCumulative(event.usage)
        if (event is ProviderEvent.BlockDelta) outputBytes += event.delta.toByteArray().size
        emit(event)
    }

    fun finish(response: ProviderResponse?) {
        if (!open) return
        open = false
        val settled = if (!started) AgentTokenUsage(
            inputTokens = 0, outputTokens = 0, billingBasis = AgentBillingTokens.OPENAI,
        ) else usage
        // Keep budget settlement conservative on incomplete upstream billing data.
        // Local counts are for telemetry only and never certify a price or actual charge.
        try {
            if (started && (usage.inputTokens == null || usage.outputTokens == null)) {
                val input = usage.inputTokens ?: (ContextBudgetPolicy.estimateMessages(request.messages) +
                    ContextBudgetPolicy.estimateTextTokens(request.effectiveTools.toString()))
                val bytes = maxOf(outputBytes, response?.assistantMessage?.toString()?.toByteArray()?.size?.toLong() ?: 0L)
                val output = usage.outputTokens ?: ((bytes + 2) / 3).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                emit(ProviderEvent.Usage(usage.copy(inputTokens = input, outputTokens = output)))
            }
        } finally {
            ticket?.let { budget?.settle(it, settled.takeUnless { value -> value.isEmpty }, response != null) }
        }
    }
}
