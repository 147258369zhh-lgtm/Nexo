package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.*
import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStateFiles
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class InterruptedWorkflowRecoveryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var ledger: NexoExecutionStore
    private val scope = "orphan-session"
    private val run = RunId("orphan-run")
    private fun snapshot() = GoalPlanNotepadStore.get(context).executionSnapshot(scope)

    @Before fun reset() {
        DatabaseRegistry.deleteAllForTests(context)
        ledger = NexoExecutionStore(context)
    }

    @After fun close() {
        GoalPlanNotepadStore.get(context).deleteScope(scope)
        DatabaseRegistry.deleteAllForTests(context)
    }

    private fun start(mode: RunMode = RunMode.GOAL, owner: String = run.value) {
        val request = RunRequest(run, RunSource.CHAT, mode, HostId("native-android"), SessionId(scope))
        ledger.create(request, 1)
        ledger.append(run, ExecutionFact("admit", RunEventType.RUN_ADMITTED, 2, state = RunState.ADMITTED))
        ledger.append(run, ExecutionFact("run", RunEventType.RUN_STARTED, 3, state = RunState.RUNNING))
        val root = JSONObject().put("version", 1).put("scope_id", scope).put("mode", mode.name)
        val plan = JSONObject().put("plan_id", "plan-1").put("execution_run_id", owner).put("revision", 3)
            .put("steps", JSONArray().put(JSONObject().put("id", "write").put("title", "Save")
                .put("verification", "Check receipt").put("effect", "REVERSIBLE_WRITE").put("reversible", true)))
            .put("progress", JSONObject().put("write", JSONObject().put("state", "RUNNING")))
        if (mode == RunMode.GOAL) {
            root.put("goal", JSONObject().put("goal_id", "goal-1").put("session_id", scope)
                .put("objective", "Save").put("state", "VERIFYING").put("execution_run_id", owner)
                .put("plan_id", "plan-1").put("completion_criteria", JSONArray().put("Saved")))
            root.put("plan", plan.put("goal_id", "goal-1"))
        } else root.put("checklist", plan)
        WorkflowStateFiles(context.filesDir).write(scope, root)
    }

    @Test fun liveOwnerIsProtectedThenInterruptedExactlyOnceWithWriteVerification() {
        start()
        ledger.append(run, ExecutionFact("verify", RunEventType.TURN_STARTED, 4, state = RunState.VERIFYING))
        val initial = snapshot()
        ledger.reconcileAbandonedRuns(10, setOf(run))
        assertEquals(initial, snapshot())
        assertEquals(RunState.VERIFYING, ledger.find(run)?.state)

        ledger.reconcileAbandonedRuns(11, emptySet())
        val paused = snapshot()
        assertEquals(RunState.INTERRUPTED, ledger.find(run)?.state)
        assertEquals(GoalState.PAUSED, paused.goal?.state)
        assertEquals("Save", paused.goal?.objective)
        val step = checkNotNull(paused.plan).progress.getValue("write")
        assertEquals(PlanStepState.BLOCKED, step.state)
        assertTrue(step.recoveryVerification)
        val events = ledger.timeline(run)
        ledger.reconcileAbandonedRuns(12, emptySet())
        assertEquals(events, ledger.timeline(run))
        assertEquals(paused, snapshot())
    }

    @Test fun previouslyInterruptedPlanIsRepairedWithoutReopeningOrReplaying() {
        start(RunMode.PLAN)
        ledger.append(run, ExecutionFact("stop", RunEventType.RUN_INTERRUPTED, 4, state = RunState.INTERRUPTED))
        val events = ledger.timeline(run)
        ledger.reconcileAbandonedRuns(11, emptySet())
        val plan = checkNotNull(snapshot().checklist)
        assertEquals(4L, plan.revision)
        assertTrue(plan.progress.getValue("write").recoveryVerification)
        assertEquals(events, ledger.timeline(run))
    }

    @Test fun suspendedApprovalAndCheckpointRemainIntact() {
        start()
        ledger.append(run, ExecutionFact("wait", RunEventType.APPROVAL_SUSPENDED, 4,
            state = RunState.WAITING_FOR_APPROVAL, itemId = ItemId("approval-1"), toolName = "write_file"))
        val before = snapshot()
        ledger.reconcileAbandonedRuns(11, emptySet())
        assertEquals(RunState.WAITING_FOR_APPROVAL, ledger.find(run)?.state)
        assertEquals(before, snapshot())
    }

    @Test fun unresolvedInputSurvivesLaterRunningProjection() {
        start()
        ledger.append(run, ExecutionFact("question", RunEventType.USER_INPUT_REQUIRED, 4,
            state = RunState.WAITING_USER, itemId = ItemId("input-1"), payloadRef = "nexo-input://fixture/input-1"))
        ledger.append(run, ExecutionFact("later", RunEventType.TURN_STARTED, 5, state = RunState.RUNNING))
        val before = snapshot()
        ledger.reconcileAbandonedRuns(11, emptySet())
        assertEquals(before, snapshot())
        assertEquals(1, ledger.unresolvedUserInputs().size)
        assertTrue(ledger.timeline(run).none { it.fact.type == RunEventType.RUN_INTERRUPTED })
    }

    @Test fun anotherOwnerInTheSameConversationIsNeverInterrupted() {
        start(owner = "other-owner")
        val before = snapshot()
        ledger.reconcileAbandonedRuns(11, emptySet())
        assertEquals(RunState.INTERRUPTED, ledger.find(run)?.state)
        assertEquals(before, snapshot())
    }
}
