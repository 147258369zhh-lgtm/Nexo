package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetRecord
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice

interface RunModelBudgetPort {
    fun reserve(request: ProviderRequest, embeddedLocal: Boolean): RunModelBudgetTicket
    fun settle(ticket: RunModelBudgetTicket, usage: AgentTokenUsage?, successful: Boolean)
}

data class RunModelBudgetTicket(
    val record: ModelBudgetRecord,
    val price: AgentTokenPrice?,
    val local: Boolean,
    val outputTokenCeiling: Int? = null,
)
