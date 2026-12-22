package io.github.mangi.nexo.agent.workflow

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkflowCompletionTest {
    private val store get() = GoalPlanNotepadStore.get(RuntimeEnvironment.getApplication())
    private val scope = "completion"
    private fun policy(id: String) = WorkflowRunPolicy(RunMode.GOAL, id, scope, false) { store.executionSnapshot(scope) }
    private fun current() = requireNotNull(store.executionSnapshot(scope).goal)
    private fun start(): WorkflowRunPolicyEngine {
        val owner = policy("first")
        val result = store.goalManage(scope, JSONObject().put("action", "create")
            .put("objective", "Explain the result").put("completion_criteria", JSONArray().put("Result checked"))
            .put("start_immediately", true), policy = owner)
        assertTrue(result.toString(), result.getBoolean("ok"))
        return owner
    }

    private fun finish(owner: WorkflowRunPolicyEngine, evidence: String? = null): JSONObject {
        val args = JSONObject().put("action", "finish").put("summary", "done")
        if (evidence != null) args.put("criteria_evidence", JSONArray().put(
            JSONObject().put("criterion", "Result checked").put("evidence", JSONArray().put(evidence))))
        return store.goalManage(scope, args, policy = owner)
    }

    private fun record(owner: WorkflowRunPolicyEngine, call: String): String {
        owner.observe(AgentEvent.ToolFinished(1, call, "stat_file", "exists", 0, 0, success = true))
        return requireNotNull(owner.receiptLabel(call))
    }

    @Test fun lateReplyCannotCompleteAPausedGoal() {
        val owner = start()
        store.interrupt(owner, "pause", budget = false, input = false)
        val paused = current()
        assertEquals(GoalState.PAUSED, paused.state)
        store.completeGoalDirectly(scope, owner, "late")
        assertEquals(paused, current())
        assertFalse(finish(owner).getBoolean("ok"))
        assertEquals(paused, current())
    }

    @Test fun lateRunCannotFinishOrPauseAfterAnotherRunAdoptsTheSameRevision() {
        val owner = start()
        val next = policy("next")
        assertTrue(store.activateGoalImmediately(scope, next).getBoolean("ok"))
        val resumed = current()
        assertFalse(finish(owner).getBoolean("ok"))
        store.completeGoalDirectly(scope, owner, "late")
        store.pauseGoalDirectly(scope, owner, "late")
        assertEquals(resumed, current())
        val receipt = record(next, "next-check")
        assertTrue(finish(next, receipt).getBoolean("ok"))
        assertEquals(GoalState.COMPLETED, current().state)
    }

    @Test fun verificationCannotBeSkippedByFinishingOrReturningProse() {
        val owner = start()
        val verify = JSONObject().put("action", "transition").put("goal_id", current().goalId.value)
            .put("transition", "start_verification")
        assertTrue(store.goalManage(scope, verify, policy = owner).getBoolean("ok"))
        assertFalse(finish(owner).getBoolean("ok"))
        store.completeGoalDirectly(scope, owner, "not checked")
        assertEquals(GoalState.VERIFYING, current().state)
        assertNull(current().completionNote)
        val receipt = record(owner, "verified")
        assertEquals("GOAL_EVIDENCE_REQUIRED", finish(owner, "missing").getString("code"))
        assertTrue(finish(owner, receipt).getBoolean("ok"))
        assertEquals(1, current().completionNote?.evidence?.size)
    }

    @Test fun staleGoalActionsCannotChangeTheCurrentRevisionOrAnotherRun() {
        val owner = start()
        val original = current()
        val next = policy("next")
        assertTrue(store.activateGoalImmediately(scope, next).getBoolean("ok"))
        val resumed = current()
        for (action in listOf("update", "pause", "finish")) {
            val args = JSONObject().put("action", action).put("goal_id", original.goalId.value)
                .put("expected_revision", original.revision).put("objective", "late")
            val late = store.goalManage(scope, args, policy = owner)
            assertEquals(late.toString(), "GOAL_EXECUTION_CHANGED", late.optString("code"))
            assertEquals(resumed, current())
            val stale = store.goalManage(scope, args.put("expected_revision", original.revision + 1), policy = next)
            assertEquals(stale.toString(), "GOAL_REVISION_CONFLICT", stale.optString("code"))
            assertEquals(resumed, current())
            val other = store.goalManage(scope, args.put("goal_id", "unrelated")
                .put("expected_revision", resumed.revision), policy = next)
            assertEquals(other.toString(), "GOAL_SCOPE_MISMATCH", other.optString("code"))
            assertEquals(resumed, current())
        }
        assertTrue(store.goalManage(scope, JSONObject().put("action", "pause"), policy = next).getBoolean("ok"))
        assertEquals(GoalState.PAUSED, current().state)
    }

    @Test fun plainTextCannotCompleteGoalWithoutEvidence() {
        val owner = start()
        store.completeGoalDirectly(scope, owner, "plain answer")
        assertEquals(GoalState.RUNNING, current().state)
        assertNull(current().completionNote)
        assertEquals("GOAL_EVIDENCE_REQUIRED", finish(owner).getString("code"))
    }
}
