package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.*
import org.junit.Assert.*
import org.junit.Test

class WorkflowContinuationCheckTest {
    private val old = WorkflowSnapshot("conversation", goal = GoalSpec(GoalId("goal"), SessionId("session"),
        objective = "Deliver", completionCriteria = listOf("Verified")),
        checklist = PlanDocument(PlanId("checklist"), null, 1, listOf(PlanStep("one", "Inspect", "",
            effectClass = EffectClass.READ, verification = "Observed", reversible = true))))

    @Test fun onlyExplicitExecutionOfASavedWorkflowNeedsReconciliation() {
        fun needs(prompt: String, mode: RunMode, recovered: Boolean = false, state: WorkflowSnapshot = old) =
            WorkflowContinuationCheck.requiresLedger(mode, WorkflowContinuationCheck.isExplicit(prompt),
                WorkflowRunPolicy.reviewOnly(prompt), recovered) { state }
        assertTrue(needs("请继续上次的目标", RunMode.GOAL))
        assertTrue(needs("Resume the checklist", RunMode.PLAN))
        assertFalse(needs("继续", RunMode.CHAT))
        assertFalse(needs("继续完善计划，先不要执行", RunMode.PLAN))
        assertFalse(needs("先说明目前进度", RunMode.GOAL))
        assertFalse(needs("继续", RunMode.GOAL, recovered = true))
        assertFalse(needs("继续", RunMode.GOAL, state = old.copy(goal = old.goal!!.copy(state = GoalState.COMPLETED))))
        assertFalse(needs("继续", RunMode.PLAN, state = old.copy(checklist = null)))
    }

    @Test fun ordinaryConversationResumesOnlyAnUnambiguousLiveTarget() {
        fun mode(prompt: String, state: WorkflowSnapshot = old) = WorkflowContinuationCheck.continuationMode(prompt, state)
        assertEquals(RunMode.CHAT, mode("继续"))
        assertEquals(RunMode.PLAN, mode("按此计划执行"))
        assertEquals(RunMode.GOAL, mode("继续当前持久目标"))
        assertEquals(RunMode.GOAL, mode("继续", old.copy(checklist = null)))
        assertEquals(RunMode.CHAT, mode("继续读这本书", old.copy(checklist = null)))
        assertEquals(RunMode.CHAT, mode("继续完善计划，先不要执行"))
        assertEquals(RunMode.CHAT, mode("继续目标", old.copy(goal = old.goal!!.copy(state = GoalState.COMPLETED))))
    }

    @Test fun unresolvedEffectsStopBeforeAnyModelRequestIsAllowed() {
        val failure = assertThrows(AgentModelFailure::class.java) {
            WorkflowContinuationCheck.verify { error(RuntimeGoalEditCommand.REVIEW_REQUIRED) }
        }
        assertEquals("WORKFLOW_RECOVERY_EFFECT_REVIEW_REQUIRED", failure.code)
        assertFalse(failure.retryable)
    }
}
