package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStepRecovery
import io.github.zhh_lgtm.nexo.application.api.WorkflowStateEngine
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkflowRunPolicyTest {
    private val id = GoalId("goal-current")
    private val goal = GoalSpec(id, SessionId("scope"), objective = "交付结果",
        completionCriteria = listOf("文件存在", "校验通过"))
    private val step = PlanStep("write", "写入", "", effectClass = EffectClass.REVERSIBLE_WRITE,
        verification = "核对文件", reversible = true)
    private val plan = PlanDocument(PlanId("plan"), null, 1, listOf(step), executionRunId = "run",
        progress = mapOf(step.id to PlanStepProgress(PlanStepState.RUNNING)))
    private var state = WorkflowSnapshot("scope")
    private fun policy(mode: RunMode, review: Boolean = false, resume: Boolean = false) =
        WorkflowRunPolicy(mode, "run", "scope", review, resume, requirePlanReview = mode == RunMode.PLAN && !resume) { state }
    private fun allowsWrite(policy: WorkflowRunPolicy) =
        policy.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject())
    private fun transition(name: String) = JSONObject().put("action", "transition").put("transition", name).put("goal_id", id.value)
    private fun result(call: String, unknown: Boolean = false) = AgentEvent.ToolFinished(1, call,
        "stat_file", "exists", 0, 0, success = true, effectUnknown = unknown)

    @Test fun researchBeforeDraftExposesReadsWithoutUnlockingWrites() {
        val p = policy(RunMode.PLAN)
        fun read() = p.allows("read_file", EffectClass.READ, JSONObject())
        assertTrue(p.beginModelRound().presentReply)
        assertTrue(p.beginModelRound().hostedRead)
        assertTrue(p.visible("read_file", EffectClass.READ))
        assertTrue(read())
        assertTrue(p.allows("request_user_input", EffectClass.READ, JSONObject()))
        assertFalse(p.allows("notepad_manage", EffectClass.READ, JSONObject().put("action", "replace")))
        state = state.copy(checklist = plan.copy(executionRunId = "old-run"))
        assertTrue(p.beginModelRound().presentReply)
        assertTrue(read())
        state = state.copy(checklist = plan.copy(progress = emptyMap()))
        assertTrue(p.beginModelRound().presentReply)
        assertTrue(read())
        state = state.copy(checklist = plan.copy(steps = listOf(step.copy(effectClass = EffectClass.READ))))
        assertTrue(p.beginModelRound().hostedRead)
        assertTrue(p.visible("read_file", EffectClass.READ))
        assertTrue(read())
        assertFalse(allowsWrite(p))
        assertFalse(p.allows("notepad_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "append")))
    }

    @Test fun ordinaryChatDoesNotWaitForAPlanOrStartAutomaticContinuation() {
        val p = policy(RunMode.CHAT)
        assertTrue(p.beginModelRound().presentReply)
        assertTrue(p.beginModelRound().hostedRead)
        assertTrue(allowsWrite(p)) // Stage only; the permission gate is independent.
        assertNull(p.nextInstruction())
        assertNull(p.incompleteOutcome())
    }

    @Test fun reviewPlanStillPublishesItsDraftBeforeSubstantiveWorkAndNeverWrites() {
        val p = policy(RunMode.PLAN, review = true)
        assertTrue(p.beginModelRound().hostedRead)
        assertTrue(p.allows("stat_file", EffectClass.READ, JSONObject()))
        state = state.copy(checklist = plan.copy(reviewOnly = true, progress = emptyMap()))
        assertTrue(p.beginModelRound().presentReply)
        assertTrue(p.allows("stat_file", EffectClass.READ, JSONObject()))
        assertFalse(allowsWrite(p))
        assertNull(p.nextInstruction())
    }

    @Test fun blockedStepDoesNotFinishAPlanWithIndependentWorkRemaining() {
        val p = policy(RunMode.PLAN)
        val independent = step.copy(id = "next")
        val dependent = step.copy(id = "dependent", dependsOn = setOf(step.id))
        val progress = mapOf(step.id to PlanStepProgress(PlanStepState.BLOCKED, "waiting"))
        state = state.copy(checklist = plan.copy(steps = listOf(step, independent, dependent), progress = progress))
        assertFalse(WorkflowStepRecovery.waiting(requireNotNull(state.checklist)))
        state = state.copy(checklist = plan.copy(steps = listOf(step, dependent), progress = progress))
        assertNull(p.nextInstruction())
        assertTrue(WorkflowStepRecovery.waiting(requireNotNull(state.checklist)))
        assertNull(p.incompleteOutcome())
    }

    @Test fun suspendedGoalCanBeReportedButIsNotSuccessful() {
        val p = policy(RunMode.GOAL)
        state = state.copy(goal = goal.copy(state = GoalState.RUNNING))
        p.activateGoal(id, goal.revision)
        state = state.copy(goal = goal.copy(state = GoalState.BUDGET_PAUSED))
        assertTrue(p.beginModelRound().presentReply)
        assertNull(p.nextInstruction())
        assertTrue(WorkflowStateEngine.isPaused(requireNotNull(state.goal).state))
        assertFalse(WorkflowStateEngine.isTerminal(requireNotNull(state.goal).state))
        assertNull(p.incompleteOutcome())
        state = state.copy(goal = goal.copy(state = GoalState.COMPLETED))
        assertNull(p.incompleteOutcome())
    }

    @Test fun approvedScopeUnlocksPlanWithoutRunningRitual() {
        val p = policy(RunMode.PLAN)
        assertFalse(allowsWrite(p))
        state = state.copy(checklist = plan.copy(executionRunId = "old-run"))
        assertFalse(allowsWrite(p))
        state = state.copy(checklist = plan.copy(progress = emptyMap()))
        assertFalse(allowsWrite(p))
        p.grantPlan(plan.copy(reviewOnly = true))
        assertFalse(allowsWrite(p))
        p.grantPlan(requireNotNull(state.checklist))
        assertTrue(allowsWrite(p))
        state = state.copy(checklist = plan)
        p.refreshVisibility()
        assertTrue(allowsWrite(p))
        assertTrue(p.visible("write_file", EffectClass.REVERSIBLE_WRITE))
        assertFalse(allowsWrite(policy(RunMode.PLAN, review = true)))
        val next = policy(RunMode.PLAN)
        next.grantPlan(plan.copy(reviewOnly = true))
        assertFalse(allowsWrite(next))
        assertFalse(next.visible("write_file", EffectClass.REVERSIBLE_WRITE))
        assertTrue(next.allows("read_file", EffectClass.READ, JSONObject()))
        assertTrue(allowsWrite(policy(RunMode.CHAT)))
    }

    @Test fun evidenceBelongsToTheRunningStepAndCannotSurviveARetry() {
        val p = policy(RunMode.PLAN, resume = true)
        p.observe(result("before"))
        assertNull(p.evidenceRef(p.receiptLabel("before").orEmpty(), step.id))
        state = state.copy(checklist = plan)
        p.observe(result("unknown", unknown = true))
        assertNull(p.receiptLabel("unknown"))
        p.observe(result("confirmed"))
        val label = requireNotNull(p.receiptLabel("confirmed"))
        assertNotNull(p.evidenceRef(label, step.id))
        assertNull(p.evidenceRef(label, "another-step"))
        p.clearStepEvidence(step.id)
        assertNull(p.evidenceRef(label, step.id))
    }

    @Test fun existingGoalCannotBeStartedOrVerifiedWithoutCurrentRunDecision() {
        val goalPlan = plan.copy(goalId = id)
        state = state.copy(goal = goal.copy(state = GoalState.WAITING_PLAN_APPROVAL, planId = goalPlan.planId), plan = goalPlan)
        val p = policy(RunMode.GOAL)
        assertFalse(p.ownsActiveGoal(id))
        assertFalse(p.allows("goal_manage", EffectClass.REVERSIBLE_WRITE, transition("start_running"), child = true))
        assertTrue(policy(RunMode.GOAL, resume = true).allows("goal_manage", EffectClass.REVERSIBLE_WRITE, transition("start_running")))
        assertFalse(policy(RunMode.GOAL, review = true, resume = true)
            .allows("goal_manage", EffectClass.REVERSIBLE_WRITE, transition("start_running")))
        state = state.copy(goal = goal.copy(state = GoalState.RUNNING))
        assertFalse(p.ownsActiveGoal(id))
        assertNull(p.completionReferences(requireNotNull(state.goal), emptyList()))
        p.activateGoal(id, goal.revision)
        assertTrue(allowsWrite(p))
        assertTrue(p.ownsActiveGoal(id))
        state = state.copy(goal = goal.copy(state = GoalState.WAITING_USER, revision = goal.revision + 1))
        assertFalse(p.ownsActiveGoal(id))
        assertNull(p.completionReferences(requireNotNull(state.goal), emptyList()))
        assertNull(p.nextInstruction())
    }

    @Test fun goalBeforeStepAndRecoveredWriteHaveReadOnlyBoundaries() {
        val p = policy(RunMode.GOAL, resume = true)
        val goalPlan = plan.copy(goalId = id)
        state = state.copy(goal = goal.copy(state = GoalState.RUNNING, planId = goalPlan.planId), plan = goalPlan.copy(progress = emptyMap()))
        p.activateGoal(id, goal.revision)
        assertTrue(allowsWrite(p))
        state = state.copy(plan = goalPlan.copy(progress = mapOf(step.id to PlanStepProgress(PlanStepState.RUNNING,
            recoveryVerification = true))))
        p.refreshVisibility()
        assertFalse(p.visible("write_file", EffectClass.REVERSIBLE_WRITE))
        assertFalse(allowsWrite(p))
        assertFalse(p.allows("notepad_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "replace")))
        assertTrue(p.allows("read_file", EffectClass.READ, JSONObject()))
        assertFalse(p.allows("goal_manage", EffectClass.REVERSIBLE_WRITE, transition("start_verification")))
        state = state.copy(plan = goalPlan.copy(progress = mapOf(step.id to PlanStepProgress(PlanStepState.DONE, evidenceRef = "checked"))))
        p.refreshVisibility()
        assertTrue(p.allows("goal_manage", EffectClass.REVERSIBLE_WRITE, transition("start_verification")))
    }

    @Test fun goalCompletionRequiresDistinctVerifiedReceiptsFromItsOwnRevision() {
        val p = policy(RunMode.GOAL)
        state = state.copy(goal = goal.copy(state = GoalState.RUNNING))
        p.observe(result("before"))
        assertNull(p.receiptLabel("before"))
        p.activateGoal(id, goal.revision)
        p.observe(result("execution"), "file1")
        val execution = requireNotNull(p.receiptLabel("execution"))
        val verified = goal.copy(state = GoalState.VERIFYING)
        assertNull(p.completionReferences(requireNotNull(state.goal), listOf(execution, execution)))
        state = state.copy(goal = verified)
        p.observe(result("a"), "file1")
        p.observe(result("duplicate"), "file1")
        p.observe(result("b"), "file2")
        val evidence = listOf("a", "b").map { requireNotNull(p.receiptLabel(it)) }
        assertNull(p.completionReferences(verified, listOf(execution, evidence.last())))
        assertNull(p.completionReferences(verified, listOf(evidence.first(), requireNotNull(p.receiptLabel("duplicate")))))
        assertNull(p.completionReferences(verified.copy(revision = 1), evidence))
        assertNull(p.completionReferences(verified.copy(goalId = GoalId("wrong-goal")), evidence))
        assertEquals(2, p.completionReferences(verified, evidence)?.size)
    }

    @Test fun naturalRepliesContinueUnfinishedWorkButRepeatedNonProgressStops() {
        val p = policy(RunMode.GOAL)
        state = state.copy(goal = goal.copy(state = GoalState.RUNNING))
        p.activateGoal(id, goal.revision)
        assertNull(policy(RunMode.CHAT).nextInstruction())
        assertTrue(p.recordNudgeCheck())
        assertFalse(p.recordNudgeCheck())
        p.observe(result("found"))
        assertTrue(p.recordNudgeCheck())
        assertFalse(p.recordNudgeCheck())
        p.observe(result("unknown", unknown = true))
        assertFalse(p.recordNudgeCheck())
        assertNull(p.incompleteOutcome())
        state = state.copy(goal = goal.copy(state = GoalState.COMPLETED))
        assertNull(p.nextInstruction())
    }

    @Test fun reviewLockAppliesInOrdinaryChatAndSurvivesAutomaticPlanning() {
        val p = WorkflowRunPolicy(RunMode.CHAT, "run", "scope", true, allowAutoEscalation = true) { state }
        assertFalse(allowsWrite(p))
        assertFalse(p.visible("write_file", EffectClass.REVERSIBLE_WRITE))
        assertTrue(p.requiresReadOnlySubagent())
        assertTrue(p.allows("subagent", EffectClass.REVERSIBLE_WRITE, JSONObject()))
        assertFalse(p.escalateFromChat(RunMode.GOAL))
        assertFalse(p.escalateFromChat(RunMode.PLAN))
        assertEquals(RunMode.CHAT, p.mode)
        state = state.copy(checklist = plan)
        assertFalse(allowsWrite(p))
        assertTrue(p.allows("read_file", EffectClass.READ, JSONObject()))
        assertTrue(WorkflowRunPolicy.reviewOnly("只看方案"))
        assertTrue(WorkflowRunPolicy.requiresReview("先做计划，然后直接执行"))
    }

    @Test fun hardRecoveryRequiresVerificationEvenWithoutAChecklist() {
        val p = policy(RunMode.PLAN, resume = true)
        p.requireEffectReview()
        p.grantPlan(plan)
        assertFalse(allowsWrite(p))
        assertFalse(p.visible("subagent", EffectClass.HIGH_RISK))
        assertTrue(p.allows("stat_file", EffectClass.READ, JSONObject()))
        assertEquals("WORKFLOW_RECOVERY_EFFECT_REVIEW_REQUIRED", p.incompleteOutcome()?.code)
    }

    @Test fun oldOrUnknownEvidenceMustNeverFallBackToAnotherReceipt() {
        val p = policy(RunMode.GOAL)
        val first = goal.copy(state = GoalState.VERIFYING)
        state = state.copy(goal = first)
        p.activateGoal(id, first.revision)
        p.observe(result("old"))
        val old = requireNotNull(p.receiptLabel("old"))
        val current = first.copy(revision = first.revision + 1)
        state = state.copy(goal = current)
        p.activateGoal(id, current.revision)
        assertEquals(emptyList<String>(), p.completionReferences(current, emptyList()))
        p.observe(result("fresh"))
        val fresh = requireNotNull(p.receiptLabel("fresh"))
        assertNull(p.completionReferences(current, listOf(old)))
        assertNull(p.completionReferences(current, listOf(fresh, "unknown")))
        assertEquals(1, p.completionReferences(current, emptyList())?.size)
    }

    @Test fun explicitReviewPhrasingsDoNotStartExecution() {
        listOf("只给我个方案，别动", "先别执行，等我看完", "等我看完以后才能改", "Plan only, please.", "先列清单，不要先执行", "先不干活我们先把计划做扎实")
            .forEach { assertTrue(it, WorkflowRunPolicy.reviewOnly(it)) }
        assertFalse(WorkflowRunPolicy.reviewOnly("先列清单，然后直接执行"))
    }
}
