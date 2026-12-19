package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.RunModelBudgetPort
import io.github.mangi.nexo.agent.runtime.mergeCumulative

/** One reservation per transport attempt, including internal compatibility retries. */
inline fun accountModelRequest(
    request: ProviderRequest,
    budget: RunModelBudgetPort?,
    local: Boolean,
    noinline onEvent: (ProviderEvent) -> Unit,
    send: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
): ProviderResponse {
    if (budget == null) return send(request, onEvent)
    var ticket = budget.reserve(request, local)
    var usage: AgentTokenUsage? = null
    var started = false
    var successful = false
    var ticketOpen = true
    try {
        val ceiling = listOfNotNull(request.budgetOutputTokenCeiling, ticket.outputTokenCeiling).minOrNull()
        val response = send(request.copy(budgetOutputTokenCeiling = ceiling)) { event ->
            if (event == ProviderEvent.RequestStarted) {
                if (started) {
                    // A persistence failure may occur after the debit. Never submit that ticket twice.
                    ticketOpen = false
                    budget.settle(ticket, usage, false)
                    ticket = budget.reserve(request, local)
                    ticketOpen = true
                    usage = null
                }
                started = true
            }
            if (event is ProviderEvent.Usage) usage = (usage ?: AgentTokenUsage()).mergeCumulative(event.usage)
            onEvent(event)
        }
        successful = true
        return response
    } finally {
        if (ticketOpen) {
            val settledUsage = if (started) usage else AgentTokenUsage(
                inputTokens = 0, outputTokens = 0, billingBasis = AgentBillingTokens.OPENAI,
            )
            budget.settle(ticket, settledUsage, successful)
        }
    }
}
