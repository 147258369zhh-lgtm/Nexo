package io.github.mangi.nexo.data.model

import io.github.zhh_lgtm.nexo.kernel.api.RunBudget

internal data class GoalUsage(
    val rounds: Long = 0,
    val tools: Long = 0,
    val duration: Long = 0,
    val cost: Long = 0,
    val chargeUnknown: Boolean = false,
) {
    fun remaining(budget: RunBudget): RunBudget? {
        if (budget.hardRounds?.let { rounds >= it } == true ||
            budget.hardToolCalls?.let { tools >= it } == true ||
            budget.hardDurationMs?.let { duration >= it } == true ||
            budget.costLimitMicros?.let { chargeUnknown || cost >= it } == true) return null
        return budget.copy(
            hardRounds = budget.hardRounds?.let { (it - rounds).toInt() },
            softRounds = budget.softRounds?.let { (it - rounds).coerceAtLeast(1).toInt() },
            hardToolCalls = budget.hardToolCalls?.let { (it - tools).toInt() },
            softToolCalls = budget.softToolCalls?.let { (it - tools).coerceAtLeast(1).toInt() },
            hardDurationMs = budget.hardDurationMs?.minus(duration),
            softDurationMs = budget.softDurationMs?.let { (it - duration).coerceAtLeast(1) },
            costLimitMicros = budget.costLimitMicros?.minus(cost),
        )
    }
}
