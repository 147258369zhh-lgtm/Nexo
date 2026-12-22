package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkflowChecklistTest {
    private val run = WorkflowChecklist("current")
    private val evidence = WorkflowEvidence()
    private var plan: PlanDocument? = null

    private fun step(id: String, effect: String = "READ") =
        JSONObject().put("id", id).put("title", id).put("effect", effect)

    private fun set(vararg steps: JSONObject) = JSONObject().put("action", "set").put("steps", JSONArray(steps.toList()))
    private fun update(id: String, status: String, expected: Long? = null) =
        JSONObject().put("action", "update_step").put("step_id", id).put("status", status).put("expected_revision", expected)

    private fun commit(args: JSONObject): PlanDocument {
        val old = plan
        val next = run.apply(old, args, RunMode.PLAN, review = false, canAdopt = true) { id, step ->
            evidence.reference(id, step, null)
        }
        if (next != old) {
            plan = next
            run.committed(old, next, args, evidence::forget)
        }
        return next
    }

    private fun rejected(code: String, args: JSONObject) {
        val before = plan
        assertEquals(code, runCatching { commit(args) }.exceptionOrNull()?.message)
        assertSame(before, plan)
    }

    @Test fun staleUpdatesMergeWithCurrentProgressEvenAfterRestart() {
        commit(set(step("a"), step("b")))
        commit(update("a", "done", 1))
        assertEquals(PlanStepState.RUNNING, commit(update("b", "running", 1)).progress.getValue("b").state)
        val next = WorkflowChecklist("current").apply(plan, update("a", "running", 1), RunMode.PLAN, false, true) { _, _ -> null }
        assertEquals(PlanStepState.DONE, next.progress.getValue("a").state)
        assertEquals(PlanStepState.RUNNING, next.progress.getValue("b").state)
    }

    @Test fun futureRevisionCannotCreateOrReplaceAChecklist() {
        rejected("PLAN_REVISION_CONFLICT", set(step("a")).put("expected_revision", 1))
        commit(set(step("a")))
        rejected("PLAN_REVISION_CONFLICT", set(step("b")).put("expected_revision", 3))
    }

    @Test fun staleReplacementPreservesUnmentionedStepsAndTheirProgress() {
        commit(set(step("a"), step("b")))
        commit(update("b", "done"))
        val merged = commit(set(step("a"), step("c")).put("expected_revision", 1))
        assertEquals(setOf("a", "b", "c"), merged.steps.map { it.id }.toSet())
        assertEquals(PlanStepState.DONE, merged.progress.getValue("b").state)
    }

    @Test fun inlineAndIncrementalWritesRequirePrerequisitesAndCannotReuseAnotherAttempt() {
        val write = step("b", "REVERSIBLE_WRITE").put("depends_on", JSONArray(listOf("a")))
        commit(set(step("a"), write))
        rejected("CHECKLIST_STEP_NOT_READY", update("b", "running"))
        commit(update("a", "done"))
        commit(update("b", "running"))
        evidence.record("call", "event", "save", "report", null, plan)
        commit(update("b", "running").put("detail", "still running"))
        assertEquals("event", commit(update("b", "done")).progress.getValue("b").evidenceRef)
        commit(update("b", "pending"))
        commit(update("b", "running"))
        assertNull(commit(update("b", "done")).progress.getValue("b").evidenceRef)
        assertEquals(PlanStepState.DONE, commit(set(step("a"), write.put("status", "done"))).progress.getValue("b").state)
    }

    @Test fun interruptedWriteRequiresFreshEvidenceBeforeRetryOrCompletion() {
        commit(set(step("write", "REVERSIBLE_WRITE")))
        val started = commit(update("write", "running"))
        plan = WorkflowStepRecovery.resumeInput(started, "current")
        assertTrue(commit(update("write", "pending")).progress.getValue("write").recoveryVerification)
        assertTrue(commit(set(step("other"))).progress.getValue("write").recoveryVerification)
        val retry = update("write", "running").put("verified_not_applied", true)
        assertTrue(commit(retry).progress.getValue("write").recoveryVerification)
        assertTrue(commit(update("write", "done")).progress.getValue("write").recoveryVerification)
        evidence.record("check", "verified", "stat", "path", null, plan)
        assertFalse(commit(retry).progress.getValue("write").recoveryVerification)
        evidence.record("save", "saved", "save", "path", null, plan)
        assertEquals(PlanStepState.DONE, commit(update("write", "done")).progress.getValue("write").state)
    }

    @Test fun completionRejectsWrongPhaseRevisionAndDuplicateEvidence() {
        val goal = GoalSpec(GoalId("g"), SessionId("s"), objective = "deliver", state = GoalState.RUNNING)
        val verifying = goal.copy(state = GoalState.VERIFYING)
        evidence.record("first", "execution", "stat", "a", goal, null)
        evidence.record("check", "checked", "stat", "a", verifying, null)
        evidence.record("repeat", "duplicate", "stat", "a", verifying, null)
        assertNull(evidence.completion(verifying, listOf("execution")))
        assertNull(evidence.completion(verifying, listOf("checked", "duplicate")))
        assertNull(evidence.completion(verifying, listOf("checked", "missing")))
        assertEquals(listOf("checked"), evidence.completion(verifying, emptyList()))
        assertEquals(emptyList<String>(), evidence.completion(verifying.copy(revision = 2), emptyList()))
    }
}
