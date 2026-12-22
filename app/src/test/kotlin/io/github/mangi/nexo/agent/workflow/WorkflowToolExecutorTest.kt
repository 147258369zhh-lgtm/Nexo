package io.github.mangi.nexo.agent.workflow

import android.app.Application
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.capability.NexoExecutionGate
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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
class WorkflowToolExecutorTest {
    @Test fun weakModelPlanArrayIsRejectedDuringReadOnlyReview() = runBlocking {
        NexoExecutionStore(context).use { ledger ->
            val controller = AgentRunController()
            val run = request().copy(mode = RunMode.PLAN, source = RunSource.CHAT)
            val recorder = NexoExecutionRecorder(ledger, run)
            recorder.bindController(controller)
            recorder.start()
            val state = GoalPlanNotepadStore.get(context)
            val policy = WorkflowRunPolicy(RunMode.PLAN, "workflow-run", scope, false,
                requirePlanReview = true) { state.executionSnapshot(scope) }
            controller.workflowPolicy = policy
            try {
                val message = JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("id", "draft")
                    .put("function", JSONObject().put("name", "plan_manage")
                        .put("arguments", JSONArray().put("Inspect the source")))))
                val call = AgentToolProtocol.parseToolCalls(message, preserveInvalidShape = true).single()
                val draft = JSONObject(RunToolArguments.normalizeWorkflowToolCall(call).argumentsJson)
                val rejected = invoke(controller, call.name, draft)
                assertEquals("PLAN_STRUCTURED_PROPOSAL_REQUIRED", rejected.getString("code"))
                assertNull(state.executionSnapshot(scope).checklist)
                assertFalse(policy.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()))
                assertFalse(policy.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, draft, child = true))
                recorder.finish(AgentRuntimeWire.RunResult("workflow-run", true, "draft"), false)
            } finally { controller.cancel() }
        }
    }

    @org.junit.Before fun initializePolicyStorage() {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = "workflow-session"
    private fun request() = RunRequest(RunId("workflow-run"), RunSource.GOAL, RunMode.GOAL,
        HostId("native-android"), sessionId = SessionId(scope))
    private fun gateRequest() = AgentRuntimeWire.RunRequest(
        runId = "workflow-run", prompt = "fixture", images = emptyList(),
        config = ModelConfig(
            baseUrl = "https://fixture.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
        ),
    )
    private suspend fun invoke(controller: AgentRunController, tool: String, args: JSONObject) =
        RuntimeInvocationScope.withControllerSuspend(controller) { WorkflowToolExecutor.execute(context, scope, tool, args) }
    private fun transition(id: String, value: String) = JSONObject().put("action", "transition")
        .put("goal_id", id).put("transition", value).put("confirmed", true).apply {
            if (value == "complete") put("completion", completedNote())
        }

    private fun completedNote() = JSONObject()
        .put("core_criteria_verified", true)
        .put("missing_noncritical_items", JSONArray().put("optional appendix"))
        .put("impact", "Core result is usable")
        .put("evidence", JSONArray().put("verification fixture passed"))
    private fun plan(revision: Long, title: String = "verify fixture") = JSONObject().put("action", "replace")
        .put("expected_revision", revision).put("steps", JSONArray().put(JSONObject().put("id", "inspect")
            .put("title", title).put("verification", "inspect real result").put("reversible", true)))

    private suspend fun preparedGoal(controller: AgentRunController): String {
        val goal = invoke(controller, "goal_manage", JSONObject().put("action", "create").put("objective", "PRIVATE_OBJECTIVE")
            .put("completion_criteria", JSONArray().put("Fixture verified")))
        assertTrue(goal.toString(), goal.getBoolean("ok"))
        val id = goal.getJSONObject("goal").getString("goal_id")
        assertTrue(invoke(controller, "goal_manage", transition(id, "start_planning")).getBoolean("ok"))
        assertTrue(invoke(controller, "plan_manage", plan(0)).getBoolean("ok"))
        return id
    }

    @Test fun autoGoalFromOrdinaryChatStartsThroughApprovalAndRequiresCriterionEvidence() = runBlocking {
        NexoExecutionStore(context).use { ledger ->
            val controller = AgentRunController()
            val recorder = NexoExecutionRecorder(ledger, request().copy(mode = RunMode.CHAT, source = RunSource.CHAT))
            recorder.bindController(controller)
            recorder.start()
            val state = GoalPlanNotepadStore.get(context)
            val policy = WorkflowRunPolicy(RunMode.CHAT, "workflow-run", scope, false,
                allowAutoEscalation = true) { state.executionSnapshot(scope) }
            controller.workflowPolicy = policy
            try {
                val goal = invoke(controller, "goal_manage", JSONObject().put("action", "create").put("objective", "Inspect")
                    .put("completion_criteria", JSONArray().put("File readable")))
                assertEquals("GOAL", goal.getString("mode_escalated"))
                val id = goal.getJSONObject("goal").getString("goal_id")
                assertTrue(invoke(controller, "goal_manage", transition(id, "start_planning")).getBoolean("ok"))
                assertTrue(invoke(controller, "plan_manage", plan(0)).getBoolean("ok"))
                assertNull(NexoAppControlConfirmation.pending.value)
                val start = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, "start_running")) }
                val approval = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals("workflow.goal.start_running", approval.capabilityId)
                assertEquals(GoalState.WAITING_PLAN_APPROVAL, state.executionSnapshot(scope).goal?.state)
                assertTrue(NexoAppControlConfirmation.approve(approval.id))
                val started = withTimeout(5_000) { start.await() }
                assertTrue(started.toString(), started.getBoolean("ok"))
                assertEquals(GoalState.RUNNING, state.executionSnapshot(scope).goal?.state)
                val progress = invoke(controller, "plan_manage", JSONObject().put("action","progress").put("step_id","inspect")
                    .put("status","done").put("detail","File opened"))
                assertTrue(progress.toString(), progress.getBoolean("ok"))
                assertTrue(invoke(controller, "goal_manage", transition(id, "start_verification")).getBoolean("ok"))
                val complete = transition(id, "complete").apply { getJSONObject("completion").remove("evidence") }
                assertEquals("GOAL_EVIDENCE_REQUIRED", invoke(controller, "goal_manage", complete).getString("code"))
                policy.observe(io.github.mangi.nexo.agent.runtime.AgentEvent.ToolFinished(1, "checked", "read_file",
                    "File opened", 0, 0, success = true))
                val receipt = requireNotNull(policy.receiptLabel("checked"))
                complete.put("criteria_evidence", JSONArray().put(JSONObject().put("criterion", "File readable")
                    .put("evidence", JSONArray().put(receipt))))
                val done = invoke(controller, "goal_manage", complete)
                assertTrue(done.toString(), done.getBoolean("ok"))
                assertEquals(GoalState.COMPLETED, state.executionSnapshot(scope).goal?.state)
                recorder.finish(AgentRuntimeWire.RunResult("workflow-run", true, "done"), false)
            } finally { controller.cancel() }
        }
    }

    @Test fun completionAppliesFromVerificationWhileStartRequiresVisibleApprovalAndPreservesVersionReferences() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController()
            val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            val state = GoalPlanNotepadStore.get(context)
            val policy = WorkflowRunPolicy(RunMode.GOAL, "workflow-run", scope, false) { state.executionSnapshot(scope) }
            controller.workflowPolicy = policy
            try {
                val id = preparedGoal(controller)
                suspend fun approveTransition(value: String) {
                    val execution = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, value)) }
                    try {
                        val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                        assertEquals("workflow.goal.$value", approval.capabilityId)
                        assertEquals(RunState.WAITING_AUTH, store.find(request().runId)?.state)
                        assertTrue(NexoAppControlConfirmation.approve(approval.id))
                        val result = withTimeout(3_000) { execution.await() }
                        assertTrue(result.toString(), result.getBoolean("ok"))
                        assertTrue(result.getString("execution_reference").startsWith("nexo-workflow://"))
                    } finally { execution.cancelAndJoin() }
                }
                approveTransition("start_running")
                assertTrue(invoke(controller, "plan_manage", JSONObject().put("action", "progress")
                    .put("step_id", "inspect").put("status", "done")).getBoolean("ok"))
                assertTrue(invoke(controller, "goal_manage", transition(id, "start_verification")).getBoolean("ok"))
                policy.observe(AgentEvent.ToolFinished(1, "checked", "read_file", "Fixture checked", 0, 0, success = true))
                val complete = transition(id, "complete").put("criteria_evidence", JSONArray().put(
                    JSONObject().put("criterion", "Fixture verified")
                        .put("evidence", JSONArray().put(requireNotNull(policy.receiptLabel("checked"))))))
                val completed = withTimeout(3_000) { invoke(controller, "goal_manage", complete) }
                assertTrue(completed.toString(), completed.getBoolean("ok"))
                assertTrue(completed.getString("execution_reference").startsWith("nexo-workflow://"))
                assertNull(NexoAppControlConfirmation.pending.value)
                assertEquals(GoalState.COMPLETED, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)

                val lateWrite = invoke(controller, "plan_manage", plan(1))
                assertEquals("WORKFLOW_TERMINAL_SIDE_EFFECT_DENIED", lateWrite.getString("code"))
                assertEquals(2L, GoalPlanNotepadStore.get(context).executionSnapshot(scope).plan?.revision)
                assertTrue(WorkflowToolExecutor.execute(context, scope, "plan_manage", JSONObject().put("action", "status")).getBoolean("ok"))

                // A fresh controller has no in-process latch; the persisted COMPLETED goal still stops writes.
                val freshController = AgentRunController().apply {
                    bindExecutionIdentity(RunRequest(RunId("fresh-run"), RunSource.GOAL, RunMode.GOAL,
                        HostId("native-android"), goalId = GoalId(id)))
                }
                val lateTool = NexoExecutionGate.authorize(context, gateRequest(), "write_file",
                    JSONObject().put("path", "late.txt").put("content", "late"),
                    freshController, System.currentTimeMillis() + 60_000, workflowScopeId = scope)
                assertEquals("WORKFLOW_TERMINAL_SIDE_EFFECT_DENIED", (lateTool as CapabilityAuthorization.Denied).code)
                assertEquals(CapabilityAuthorization.Allowed, NexoExecutionGate.authorize(context, gateRequest(), "read_file",
                    JSONObject().put("path", "late.txt"), freshController,
                    System.currentTimeMillis() + 60_000, workflowScopeId = scope))
                val events = store.timeline(request().runId)
                assertEquals(5, events.count { it.event.type == RunEventType.GOAL_UPDATED })
                assertEquals(2, events.count { it.event.type == RunEventType.PLAN_UPDATED })
                assertFalse(events.toString().contains("PRIVATE_OBJECTIVE"))
                val planItems = store.items(request().runId).filter { it.kind == ItemKind.PLAN_REVISION }
                assertTrue(planItems.isNotEmpty())
                assertTrue(planItems.all { it.payloadRef != null })
                recorder.finish(AgentRuntimeWire.RunResult("workflow-run", true, "done"), false)
            } finally { controller.cancel() }
        }
    }

    @Test fun forgedConfirmedCannotCompleteStoreGoalAndLocalRejectionPreservesState() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            val id = preparedGoal(controller)
            val direct = GoalPlanNotepadStore.get(context).goalManage(scope, transition(id, "start_running"))
            assertEquals("LOCAL_APPROVAL_REQUIRED", direct.getString("code"))
            val execution = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, "start_running")) }
            try {
                val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                NexoAppControlConfirmation.cancel(approval.id)
                assertEquals("LOCAL_APPROVAL_REJECTED", withTimeout(3_000) { execution.await() }.getString("code"))
                assertEquals(GoalState.WAITING_PLAN_APPROVAL, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)
            } finally { controller.cancel(); execution.cancelAndJoin() }
            recorder.finish(AgentRuntimeWire.RunResult("workflow-run", false, "", "stopped"), true)
        }
    }

    @Test fun directCompletionOutsideVerificationIsRejectedAndDoesNotWriteTheNote() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            val id = preparedGoal(controller)
            val direct = GoalPlanNotepadStore.get(context).goalManage(scope, transition(id, "complete"))
            assertFalse(direct.getBoolean("ok"))
            assertEquals("GOAL_EXECUTION_CHANGED", direct.getString("code"))
            val unchanged = GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal
            assertEquals(GoalState.WAITING_PLAN_APPROVAL, unchanged?.state)
            assertNull(unchanged?.completionNote)
            recorder.finish(AgentRuntimeWire.RunResult("workflow-run", false, "", "stopped"), true)
        }
    }

    @Test fun approvalForAnOlderPlanCannotStartAnEditedPlan() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            val id = preparedGoal(controller)
            val execution = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, "start_running")) }
            try {
                val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertTrue(GoalPlanNotepadStore.get(context).planManage(scope, plan(1, "changed plan")).getBoolean("ok"))
                NexoAppControlConfirmation.approve(approval.id)
                assertEquals("WORKFLOW_CHANGED_SINCE_APPROVAL", withTimeout(3_000) { execution.await() }.getString("code"))
                assertEquals(GoalState.WAITING_PLAN_APPROVAL, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)
            } finally { controller.cancel(); execution.cancelAndJoin() }
            recorder.finish(AgentRuntimeWire.RunResult("workflow-run", false, "", "stopped"), true)
        }
    }

    @Test fun pausedGoalBlocksEffectsAndRevisionCannotReuseAnOldResumeApproval() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            try {
                val id = preparedGoal(controller)
                val start = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, "start_running")) }
                try {
                    val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                    assertTrue(NexoAppControlConfirmation.approve(approval.id))
                    val started = start.await()
                    assertTrue(started.toString(), started.getBoolean("ok"))
                } finally { start.cancelAndJoin() }
                assertTrue(invoke(controller, "goal_manage", transition(id, "pause")).getBoolean("ok"))
                assertEquals(GoalState.PAUSED, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)

                val verification = transition(id, "start_verification")
                val blocked = invoke(controller, "goal_manage", verification)
                assertEquals("WORKFLOW_PAUSED_SIDE_EFFECT_DENIED", blocked.getString("code"))
                assertEquals(1L, GoalPlanNotepadStore.get(context).executionSnapshot(scope).plan?.revision)

                val freshController = AgentRunController().apply {
                    bindExecutionIdentity(RunRequest(RunId("paused-run"), RunSource.GOAL, RunMode.GOAL,
                        HostId("native-android"), goalId = GoalId(id)))
                }
                val denied = NexoExecutionGate.authorize(context, gateRequest(), "write_file",
                    JSONObject().put("path", "paused.txt").put("content", "blocked"),
                    freshController, System.currentTimeMillis() + 60_000, workflowScopeId = scope)
                assertEquals("WORKFLOW_PAUSED_SIDE_EFFECT_DENIED", (denied as CapabilityAuthorization.Denied).code)

                assertTrue(invoke(controller, "plan_manage", plan(1, "revised while paused")).getBoolean("ok"))
                val staleResume = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, "resume")) }
                try {
                    val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                    assertTrue(invoke(controller, "plan_manage", plan(2, "changed after approval")).getBoolean("ok"))
                    NexoAppControlConfirmation.approve(approval.id)
                    assertEquals("WORKFLOW_CHANGED_SINCE_APPROVAL", withTimeout(3_000) { staleResume.await() }.getString("code"))
                } finally { staleResume.cancelAndJoin() }
                assertEquals(GoalState.PAUSED, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)

                val resume = async(Dispatchers.Default) { invoke(controller, "goal_manage", transition(id, "resume")) }
                try {
                    val approval = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                    assertEquals("3", approval.parameters.toMap()["plan_revision"])
                    NexoAppControlConfirmation.approve(approval.id)
                    val resumed = resume.await()
                    assertTrue(resumed.toString(), resumed.getBoolean("ok"))
                } finally { resume.cancelAndJoin() }
                assertEquals(GoalState.RUNNING, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)
                val accepted = invoke(controller, "goal_manage", verification)
                assertTrue(accepted.toString(), accepted.getBoolean("ok"))
                assertEquals(GoalState.VERIFYING, GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.state)
                assertTrue(invoke(controller, "goal_manage", transition(id, "pause")).getBoolean("ok"))
                val revised = invoke(controller, "goal_manage", JSONObject().put("action", "revise")
                    .put("goal_id", id).put("expected_revision", 0).put("objective", "revised objective"))
                assertTrue(revised.toString(), revised.getBoolean("ok"))
                assertEquals(1L, revised.getJSONObject("goal").getLong("revision"))
                assertEquals("WAITING_PLAN_APPROVAL", revised.getJSONObject("goal").getString("state"))
                // Old plan approval does not carry to the revised objective.
                assertTrue(revised.isNull("plan"))
                assertNull(GoalPlanNotepadStore.get(context).executionSnapshot(scope).goal?.planId)
                assertTrue(revised.getString("execution_reference").startsWith("nexo-workflow://"))
            } finally {
                controller.cancel()
                recorder.finish(AgentRuntimeWire.RunResult("workflow-run", false, "", "stopped"), true)
            }
        }
    }

    @Test fun mutationWithoutARealRunRecorderIsRejectedBeforeWritingAndRevisionScopeIsEnforced(): Unit = runBlocking {
        val args = plan(0)
        assertEquals("RUN_CONTEXT_REQUIRED", WorkflowToolExecutor.execute(context, scope, "plan_manage", args).getString("code"))
        assertEquals("WORKFLOW_LEDGER_UNAVAILABLE", invoke(AgentRunController(), "plan_manage", args).getString("code"))
        assertNull(GoalPlanNotepadStore.get(context).executionSnapshot(scope).plan)
        val revisions = WorkflowRevisionStore(context)
        val reference = revisions.save(scope, "goal", JSONObject().put("content", "fixture"))
        assertThrows(IllegalArgumentException::class.java) { revisions.read("other-scope", "goal", reference) }
        assertThrows(IllegalArgumentException::class.java) { revisions.read(scope, "plan", reference) }
    }

    @Test fun ledgerWriteFailureReportsAppliedMutationAndAbortsFurtherExecution(): Unit = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            store.writableDatabase.execSQL("""CREATE TRIGGER reject_workflow BEFORE INSERT ON execution_events
                WHEN NEW.type='PLAN_UPDATED' BEGIN SELECT RAISE(ABORT,'fixture'); END""")
            val result = invoke(controller, "plan_manage", plan(0, "already saved"))
            assertEquals("WORKFLOW_RESULT_UNRECORDED", result.getString("code"))
            assertTrue(result.getBoolean("mutation_applied"))
            assertEquals("already saved", GoalPlanNotepadStore.get(context).executionSnapshot(scope).plan?.steps?.single()?.title)
            assertTrue(controller.abortFailure is WorkflowMutationCommitException)
            assertFalse(store.timeline(request().runId).any { it.event.type == RunEventType.PLAN_UPDATED })
            recorder.finish(AgentRuntimeWire.RunResult("workflow-run", false, "", "unverified"), false)
        }
    }

    @Test fun failedIntentRecordPreventsTheMutationEntirely(): Unit = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            store.writableDatabase.execSQL("""CREATE TRIGGER reject_intent BEFORE INSERT ON execution_events
                WHEN NEW.type='WORKFLOW_UPDATE_STARTED' BEGIN SELECT RAISE(ABORT,'fixture'); END""")
            val result = invoke(controller, "plan_manage", plan(0, "must not be saved"))
            assertFalse(result.getBoolean("ok"))
            assertNull(GoalPlanNotepadStore.get(context).executionSnapshot(scope).plan)
            assertFalse(store.timeline(request().runId).any { it.event.type == RunEventType.WORKFLOW_UPDATE_STARTED })
            recorder.finish(AgentRuntimeWire.RunResult("workflow-run", false, "", "fixture"), false)
        }
    }

    @Test fun optimisticConflictMergesAndRecordsExactlyOneCompletedMutation(): Unit = runBlocking {
        NexoExecutionStore(context).use { store ->
            val controller = AgentRunController(); val recorder = NexoExecutionRecorder(store, request())
            recorder.bindController(controller); recorder.start()
            val result = invoke(controller, "plan_manage", plan(9))
            assertTrue(result.getBoolean("ok"))
            assertEquals("verify fixture", GoalPlanNotepadStore.get(context).executionSnapshot(scope).plan?.steps?.single()?.title)
            val item = store.items(request().runId).single()
            assertEquals(RunState.SUCCEEDED, item.state)
            assertNotNull(item.completedAt)
            assertEquals(1, store.timeline(request().runId).count { it.event.type == RunEventType.PLAN_UPDATED })
            recorder.finish(AgentRuntimeWire.RunResult("workflow-run", true, "merged"), false)
            assertEquals(RunState.SUCCEEDED, store.find(request().runId)?.state)
        }
    }
}
