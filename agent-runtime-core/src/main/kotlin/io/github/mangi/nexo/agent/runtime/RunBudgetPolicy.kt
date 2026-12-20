package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.data.repository.AgentRuntimeLimits
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.intersect
import io.github.zhh_lgtm.nexo.run.RunBudgetDimension

/** Pure calculations shared by owner settings, run admission and goal defaults. */
object RunBudgetPolicy {
    fun main(limits: AgentRuntimeLimits): RunBudget {
        val hardDurationMs = limits.mainHardMinutes.takeIf { it > 0 }?.let { it.toLong() * 60_000L }
        return RunBudget(
            softRounds = limits.mainSoftRounds.takeIf { it > 0 },
            hardRounds = limits.mainHardRounds.takeIf { it > 0 },
            softDurationMs = hardDurationMs?.let { (it * 3L) / 4L },
            hardDurationMs = hardDurationMs,
            softToolCalls = limits.mainSoftTools.takeIf { it > 0 },
            hardToolCalls = limits.mainHardTools.takeIf { it > 0 },
        )
    }

    fun goal(limits: AgentRuntimeLimits): RunBudget = main(limits).copy(
        softRounds = limits.mainSoftRounds.takeIf { it > 0 }?.coerceAtMost(limits.goalDefaultRounds),
        hardRounds = limits.goalDefaultRounds,
        softToolCalls = limits.mainSoftTools.takeIf { it > 0 }?.coerceAtMost(limits.goalDefaultTools),
        hardToolCalls = limits.goalDefaultTools,
    )

    fun grantExpiry(startedAt: Long, hardDurationMs: Long?): Long {
        val duration = hardDurationMs ?: return Long.MAX_VALUE
        return if (duration >= Long.MAX_VALUE - startedAt) Long.MAX_VALUE else startedAt + duration
    }

    fun child(base: RunBudget, limits: AgentRuntimeLimits): RunBudget {
        return base.intersect(
            RunBudget(
                hardRounds = limits.subagentDefaultMaxRounds.takeIf { it > 0 },
                hardToolCalls = limits.subagentDefaultMaxTools.takeIf { it > 0 },
                hardDurationMs = limits.subagentDefaultTimeoutMinutes.toLong() * 60_000L,
            ),
        )
    }

    /** Proposes a finite increase only; the host still owns authorization and durable commitment. */
    fun extension(current: RunBudget, dimension: RunBudgetDimension, observed: Long): RunBudget {
        fun add(old: Long?, step: Long, ceiling: Long): Long? = old?.let {
            val base = maxOf(it, observed)
            if (base >= ceiling - step) ceiling else base + step
        }
        return when (dimension) {
            RunBudgetDimension.ROUNDS -> current.copy(
                softRounds = add(current.softRounds?.toLong(), 48, Int.MAX_VALUE.toLong())?.toInt(),
                hardRounds = add(current.hardRounds?.toLong(), 64, Int.MAX_VALUE.toLong())?.toInt())
            RunBudgetDimension.TOOL_CALLS -> current.copy(
                softToolCalls = add(current.softToolCalls?.toLong(), 96, Int.MAX_VALUE.toLong())?.toInt(),
                hardToolCalls = add(current.hardToolCalls?.toLong(), 128, Int.MAX_VALUE.toLong())?.toInt())
            RunBudgetDimension.DURATION -> current.copy(
                softDurationMs = add(current.softDurationMs, 30 * 60_000L, Long.MAX_VALUE),
                hardDurationMs = add(current.hardDurationMs, 60 * 60_000L, Long.MAX_VALUE))
        }
    }
}
