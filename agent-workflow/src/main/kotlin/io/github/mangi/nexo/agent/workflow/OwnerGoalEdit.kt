package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.run.AgentRunBudgets

data class OwnerGoalEdit(
    val goalId: GoalId,
    val revision: Long,
    val originalBudget: RunBudget,
    val objective: String,
    val criteria: List<String>,
    val budget: GoalBudgetLimits,
)

/** Edits only resource dimensions; unchanged fields round-trip exactly, including cost. */
data class GoalBudgetLimits(val rounds: Int, val toolCalls: Int, val minutes: Int) {
    fun applyTo(previous: RunBudget): RunBudget {
        require(rounds > 0 && toolCalls > 0 && minutes > 0) { "GOAL_BUDGET_INVALID" }
        val old = from(previous)
        val newRounds = if (rounds == old.rounds) previous.hardRounds else rounds
        val newTools = if (toolCalls == old.toolCalls) previous.hardToolCalls else toolCalls
        val newDuration = if (minutes == old.minutes) previous.hardDurationMs else minutes * 60_000L
        return previous.copy(
            hardRounds = newRounds,
            hardToolCalls = newTools,
            hardDurationMs = newDuration,
            softRounds = previous.softRounds?.let { minOf(it, newRounds ?: it) },
            softToolCalls = previous.softToolCalls?.let { minOf(it, newTools ?: it) },
            softDurationMs = previous.softDurationMs?.let { minOf(it, newDuration ?: it) },
        )
    }

    companion object {
        fun parse(rounds: String, toolCalls: String, minutes: String): GoalBudgetLimits? {
            val r = rounds.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val t = toolCalls.toIntOrNull()?.takeIf { it > 0 } ?: return null
            val m = minutes.toIntOrNull()?.takeIf { it > 0 } ?: return null
            return GoalBudgetLimits(r, t, m)
        }

        fun from(budget: RunBudget): GoalBudgetLimits {
            val defaults = AgentRunBudgets.forInteractiveGoal()
            return GoalBudgetLimits(
                budget.hardRounds ?: checkNotNull(defaults.hardRounds),
                budget.hardToolCalls ?: checkNotNull(defaults.hardToolCalls),
                ((budget.hardDurationMs ?: defaults.hardDurationMs ?: 60L * 60_000L) / 60_000L)
                    .coerceIn(1, Int.MAX_VALUE.toLong()).toInt(),
            )
        }
    }
}
