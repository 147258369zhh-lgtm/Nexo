package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepProgress
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowStepRecoveryTest {
    @Test
    fun waitingRequiresABlockedStepAndNoReadyWork() {
        val blockedPlan = plan(
            steps = listOf(step("blocked"), step("dependent", dependsOn = setOf("blocked"))),
            progress = mapOf("blocked" to progress(PlanStepState.BLOCKED)),
        )
        val readyPlan = plan(
            steps = listOf(step("blocked"), step("ready")),
            progress = mapOf("blocked" to progress(PlanStepState.BLOCKED)),
        )

        assertTrue(WorkflowStepRecovery.waiting(blockedPlan))
        assertFalse(WorkflowStepRecovery.waiting(readyPlan))
        assertFalse(WorkflowStepRecovery.waiting(plan(listOf(step("pending")))))
    }

    @Test
    fun requiredReceiptsRequiresEvidenceOnlyForCompletedNonReadSteps() {
        val readOnly = plan(
            steps = listOf(step("read")),
            progress = mapOf("read" to progress(PlanStepState.DONE)),
        )
        val completedWrite = plan(
            steps = listOf(step("write", EffectClass.REVERSIBLE_WRITE)),
            progress = mapOf("write" to progress(PlanStepState.DONE, evidence = "run/evidence/1")),
        )
        val missingEvidence = plan(
            steps = listOf(step("write", EffectClass.REVERSIBLE_WRITE)),
            progress = mapOf("write" to progress(PlanStepState.DONE)),
        )

        assertTrue(WorkflowStepRecovery.requiredReceipts(readOnly).isEmpty())
        assertEquals(setOf("run/evidence/1"), WorkflowStepRecovery.requiredReceipts(completedWrite))
        assertEquals(
            "GOAL_EDIT_EFFECT_REVIEW_REQUIRED",
            runCatching { WorkflowStepRecovery.requiredReceipts(missingEvidence) }.exceptionOrNull()?.message,
        )
    }

    @Test
    fun adoptBlocksInterruptedWritesAndLegacyUntrackedWritesButReschedulesReads() {
        val original = plan(
            steps = listOf(
                step("read"),
                step("write", EffectClass.NON_IDEMPOTENT_WRITE),
                step("completed", EffectClass.REVERSIBLE_WRITE),
            ),
            runId = "old-run",
            progress = mapOf(
                "read" to progress(PlanStepState.RUNNING),
                "write" to progress(PlanStepState.BLOCKED),
                "completed" to progress(PlanStepState.DONE, evidence = "evidence/complete"),
            ),
        )
        val adopted = WorkflowStepRecovery.adopt(original, "new-run", legacyGoalMayHaveExecuted = true)
        val legacy = WorkflowStepRecovery.adopt(
            plan(listOf(step("possibly-written", EffectClass.EXTERNAL_SIDE_EFFECT))),
            "new-run",
            legacyGoalMayHaveExecuted = true,
        )

        assertNull(adopted.progress["read"])
        assertEquals(PlanStepState.BLOCKED, adopted.progress.getValue("write").state)
        assertTrue(adopted.progress.getValue("write").recoveryVerification)
        assertEquals("evidence/complete", adopted.progress.getValue("completed").evidenceRef)
        assertEquals(PlanStepState.BLOCKED, legacy.progress.getValue("possibly-written").state)
        assertTrue(legacy.progress.getValue("possibly-written").recoveryVerification)
        assertEquals("new-run", adopted.executionRunId)
        assertEquals(original.revision + 1, adopted.revision)
    }

    @Test
    fun adoptReturnsTheSameUnchangedDocumentForItsCurrentRun() {
        val original = plan(listOf(step("read")), runId = "same-run")

        assertSame(original, WorkflowStepRecovery.adopt(original, "same-run", legacyGoalMayHaveExecuted = true))
    }

    @Test
    fun resumeInputMarksInterruptedWritesForVerificationAndKeepsReviewOnly() {
        val original = plan(
            steps = listOf(step("write", EffectClass.REVERSIBLE_WRITE)),
            runId = "old-run",
            reviewOnly = true,
            progress = mapOf("write" to progress(PlanStepState.RUNNING)),
        )

        val resumed = WorkflowStepRecovery.resumeInput(original, "new-run")

        assertTrue(resumed.reviewOnly)
        assertTrue(resumed.progress.getValue("write").recoveryVerification)
        assertEquals(PlanStepState.RUNNING, resumed.progress.getValue("write").state)
        assertEquals("new-run", resumed.executionRunId)
        assertEquals(original.revision + 1, resumed.revision)
    }

    @Test
    fun blockedPreservesExistingVerificationRequirement() {
        val blocked = WorkflowStepRecovery.blocked(
            progress(PlanStepState.RUNNING),
            EffectClass.NON_IDEMPOTENT_WRITE,
            "interrupted",
        )

        assertEquals(PlanStepState.BLOCKED, blocked.state)
        assertTrue(blocked.recoveryVerification)
        assertFalse(WorkflowStepRecovery.blocked(null, EffectClass.READ, "wait").recoveryVerification)
        assertTrue(
            WorkflowStepRecovery.blocked(
                progress(PlanStepState.PENDING, recoveryVerification = true),
                EffectClass.READ,
                "wait",
            ).recoveryVerification,
        )
    }

    private fun plan(
        steps: List<PlanStep>,
        progress: Map<String, PlanStepProgress> = emptyMap(),
        runId: String? = null,
        reviewOnly: Boolean = false,
    ) = PlanDocument(
        planId = PlanId("plan"),
        goalId = GoalId("goal"),
        revision = 3,
        steps = steps,
        executionRunId = runId,
        reviewOnly = reviewOnly,
        progress = progress,
    )

    private fun step(
        id: String,
        effect: EffectClass = EffectClass.READ,
        dependsOn: Set<String> = emptySet(),
    ) = PlanStep(
        id = id,
        title = id,
        description = "",
        dependsOn = dependsOn,
        effectClass = effect,
        verification = "check",
        reversible = true,
    )

    private fun progress(
        state: PlanStepState,
        evidence: String? = null,
        recoveryVerification: Boolean = false,
    ) = PlanStepProgress(state, evidenceRef = evidence, recoveryVerification = recoveryVerification)
}
