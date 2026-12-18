package io.github.zhh_lgtm.nexo.metrics

import kotlinx.coroutines.flow.StateFlow
import java.math.BigDecimal

data class AgentCnyRate(val currency: String, val multiplier: BigDecimal, val date: String, val source: String)
data class AgentCnyEstimate(val amount: BigDecimal?, val complete: Boolean, val converted: Int, val total: Int,
    val rates: List<AgentCnyRate>)

/** A missing frozen rate is unknown. Zero cost needs no exchange quote. */
fun estimateCny(
    models: List<MeteredModel>,
    frozen: (String, String) -> AgentCnyRate?,
): AgentCnyEstimate {
    var amount: BigDecimal? = null
    var complete = models.isNotEmpty()
    var converted = 0
    val used = mutableListOf<AgentCnyRate>()
    models.forEach { model ->
        val cost = AgentTokenCostEstimator.estimate(model.metrics, model.price)
        val value = cost.amount
        val rate = cost.currency?.let { frozen(model.recordId, it) }
        if (value != null && (value.signum() == 0 || rate != null)) {
            amount = (amount ?: BigDecimal.ZERO) + value.multiply(rate?.multiplier ?: BigDecimal.ONE)
            converted++
            if (rate != null && rate.currency != "CNY") used += rate
            if (!cost.complete) complete = false
        } else complete = false
    }
    return AgentCnyEstimate(amount, complete, converted, models.size, used.distinct())
}

interface MetricExchange {
    val revision: StateFlow<Long>
    fun current(currency: String): AgentCnyRate?
    fun automatic(): Boolean
    suspend fun setAutomatic(enabled: Boolean)
    suspend fun setManual(currency: String, multiplier: String?)
    suspend fun refresh(force: Boolean = false): String
    fun capture(recordId: String, currencies: Collection<String>)
    fun estimate(models: List<MeteredModel>): AgentCnyEstimate
    fun convert(cost: AgentTokenCost, recordId: String? = null): AgentTokenCost
}
