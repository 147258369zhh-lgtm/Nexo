package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.data.model.GoalUsage

import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import org.junit.Assert.*
import org.junit.Test

class GoalUsageTest {
    private val budget = RunBudget(softRounds = 50, hardRounds = 100, hardToolCalls = 10,
        hardDurationMs = 1000, costLimitMicros = 100)
    @Test fun priorWorkIsChargedOnceAndEveryHardDimensionMustHaveRoom() {
        val prior = GoalUsage(100, 3, 400, 25)
        assertNull(prior.remaining(budget))
        val higher = budget.copy(hardRounds = 200)
        assertEquals(RunBudget(softRounds = 1, hardRounds = 100, hardToolCalls = 7, hardDurationMs = 600,
            costLimitMicros = 75), prior.remaining(higher))
        assertNull(prior.copy(tools = 10).remaining(higher))
        assertNull(prior.copy(duration = 1000).remaining(higher))
        assertNull(prior.copy(cost = 100).remaining(higher))
        assertNull(prior.copy(chargeUnknown = true).remaining(higher))
    }
}
