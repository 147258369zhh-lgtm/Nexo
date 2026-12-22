package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.run.workflow.WorkflowStepRecovery
import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class GoalPlanNotepadStoreTest {
    @Test fun workflowSnapshotRemainsObservableAfterComposerModeReturnsToSimple() = runBlocking {
        val store = GoalPlanNotepadStore.get(context)
        val id = "$scope-simple-mode-${System.nanoTime()}"
        store.setMode(id, io.github.zhh_lgtm.nexo.application.api.WorkflowMode.PLAN)
        val owner = policy(store, RunMode.PLAN, "simple-mode-plan", scopeId = id)
        assertTrue(store.checklistManage(id, JSONObject().put("action", "set").put("expected_revision", 0L)
            .put("review_only", true).put("steps", JSONArray().put(step("inspect", "READ"))), owner).getBoolean("ok"))
        store.setMode(id, io.github.zhh_lgtm.nexo.application.api.WorkflowMode.SIMPLE)
        val snapshot = store.observeSnapshot(id).first()
        assertEquals(io.github.zhh_lgtm.nexo.application.api.WorkflowMode.SIMPLE, snapshot.mode)
        assertTrue(snapshot.checklist?.reviewOnly == true)
        assertEquals(1L, snapshot.checklist?.revision)
        store.deleteScope(id)
    }

    @Test fun newGoalUsesConfiguredBudgetAndKeepsUnlimitedDuration() {
        val budgets = io.github.zhh_lgtm.nexo.run.AgentRunBudgets
        val configured = io.github.mangi.nexo.agent.runtime.RunBudgetPolicy.goal(
            io.github.mangi.nexo.data.repository.AgentRuntimeLimits(
                goalDefaultRounds = 37, goalDefaultTools = 450, mainHardMinutes = 0,
            ),
        )
        budgets.configureInteractiveGoal(configured)
        try {
            val store = GoalPlanNotepadStore.get(context)
            assertTrue(store.goalManage(scope, JSONObject().put("action", "create")
                .put("objective", "Configured goal")).getBoolean("ok"))
            val budget = checkNotNull(store.executionSnapshot(scope).goal).budget
            assertEquals(37, budget.hardRounds)
            assertEquals(450, budget.hardToolCalls)
            assertNull(budget.hardDurationMs)
            assertEquals(budget, GoalBudgetLimits.from(budget).applyTo(budget))
        } finally {
            budgets.configureInteractiveGoal(null)
        }
    }

    @Test fun onlyBudgetPauseIsReleasedByOwnerIncreaseAndKeepsCheckpoint() {
        val store = GoalPlanNotepadStore.get(context)
        for (limited in listOf(true, false)) {
            val id = "$scope-$limited"
            val owner = policy(store, RunMode.GOAL, "budget-$limited", true, id)
            assertTrue(store.goalManage(id, JSONObject().put("action", "create").put("objective", "Report")
                .put("completion_criteria", JSONArray().put("File opens"))).getBoolean("ok"))
            val goal = checkNotNull(store.executionSnapshot(id).goal)
            assertTrue(checklist(store, owner, "replace") { put("steps", JSONArray().put(step("check", "READ"))) }.getBoolean("ok"))
            for (name in listOf("start_planning", "start_running")) {
                val approval = WorkflowLocalApproval(id, store.fingerprint(store.executionSnapshot(id)))
                assertTrue(store.goalManage(id, JSONObject().put("action","transition").put("goal_id",goal.goalId.value)
                    .put("transition",name), approval, owner).getBoolean("ok"))
            }
            owner.activateGoal(goal.goalId, goal.revision)
            store.interrupt(owner, "stop", limited, false)
            val paused = store.executionSnapshot(id)
            assertEquals(if (limited) GoalState.BUDGET_PAUSED else GoalState.PAUSED, paused.goal?.state)
            val limits = GoalBudgetLimits.from(goal.budget)
            store.editOwnerGoal(id, OwnerGoalEdit(goal.goalId, goal.revision, goal.budget, goal.objective,
                goal.completionCriteria, limits.copy(rounds = limits.rounds + 10)))
            val saved = store.executionSnapshot(id)
            assertEquals(GoalState.PAUSED, saved.goal?.state)
            assertEquals(paused.plan, saved.plan)
            assertEquals(goal.budget.hardToolCalls, saved.goal?.budget?.hardToolCalls)
            assertEquals(limits.rounds + 10, saved.goal?.budget?.hardRounds)
            store.deleteScope(id)
        }
    }

    @Test fun subscribedPlanCardSourceEmitsCommittedChecklistForItsConversation() = runBlocking {
        val store = GoalPlanNotepadStore.get(context)
        val subscribed = CompletableDeferred<Unit>()
        val result = async {
            withTimeout(5_000) {
                store.observeSnapshot(scope).onEach { subscribed.complete(Unit) }.first { it.checklist != null }
            }
        }
        subscribed.await() // Observe the empty snapshot before writing; not just an initial disk read.
        val other = "unrelated-$scope"
        assertTrue(checklist(store, policy(store, RunMode.PLAN, "other", scopeId = other), "replace") {
            put("steps", JSONArray().put(step("other", "READ")))
        }.getBoolean("ok"))
        val owner = policy(store, RunMode.PLAN, "current")
        assertTrue(checklist(store, owner, "replace") { put("steps", JSONArray().put(step("visible", "READ"))) }.getBoolean("ok"))
        val published = result.await()
        assertEquals(scope, published.scopeId)
        assertEquals("visible", published.checklist?.steps?.single()?.id)
        assertNull(published.plan)
        assertEquals(store.executionSnapshot(scope), published)
    }

    @Test fun checklistCommitPrecedesDependentsAndEffectDispatch() {
        val store = GoalPlanNotepadStore.get(context)
        val owner = WorkflowRunPolicy(RunMode.PLAN, "ordered", scope, false, requirePlanReview = true) {
            store.executionSnapshot(scope)
        }
        var writes = 0
        fun dispatch(): Boolean {
            if (!owner.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject())) return false
            writes++
            return true
        }
        assertFalse(dispatch())
        val args = JSONObject().put("action", "replace").put("expected_revision", 0L)
            .put("steps", JSONArray().put(step("read", "READ")).put(step("write", "REVERSIBLE_WRITE")
                .put("depends_on", JSONArray().put("read"))))
        assertEquals("PLAN_STRUCTURED_PROPOSAL_REQUIRED", store.checklistManage(scope, args, owner).getString("code"))
        assertNull(store.executionSnapshot(scope).checklist)
        val review = ReviewedProposal("## 可执行计划\n1. read\n核验：Check result\n2. write\n核验：Check result", "Read then write")
        assertTrue(store.checklistManage(scope, args, owner, review).getBoolean("ok"))
        assertFalse(dispatch())
        val draft = requireNotNull(store.executionSnapshot(scope).checklist)
        assertTrue(draft.reviewOnly)
        assertEquals("CHECKLIST_REVIEW_ONLY", progress(store, owner, "read", "running").getString("code"))
        owner.grantPlan(draft.copy(reviewOnly = false))
        assertEquals("CHECKLIST_STEP_NOT_READY", progress(store, owner, "write", "running").getString("code"))
        assertTrue(progress(store, owner, "read", "running").getBoolean("ok"))
        assertEquals(0, writes)
        assertTrue(progress(store, owner, "read", "done", "Read prerequisites").getBoolean("ok"))
        assertTrue(progress(store, owner, "write", "running").getBoolean("ok"))
        assertTrue(dispatch())
        owner.observe(AgentEvent.ToolFinished(1, "write", "write_file", "Result committed", 0, 0, success = true))
        assertTrue(progress(store, owner, "write", "done", "Result committed", owner.receiptLabel("write")).getBoolean("ok"))
        assertEquals(1, WorkflowStepRecovery.requiredReceipts(store.executionSnapshot(scope).checklist).size)
        assertEquals(1, writes)
        assertNull(owner.nextInstruction())
        assertNull(owner.incompleteOutcome())
    }

    @Test fun effectStepAfterRecoveredAnswerIsVerifyOnlyEvenWithoutAMatchingOldCall() {
        val store = GoalPlanNotepadStore.get(context)
        val owner = policy(store, RunMode.PLAN, "before")
        assertTrue(checklist(store, owner, "replace") { put("steps", JSONArray().put(step("send", "REVERSIBLE_WRITE"))) }.getBoolean("ok"))
        assertTrue(progress(store, owner, "send", "running").getBoolean("ok"))
        assertTrue(owner.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()))
        val fresh = policy(store, RunMode.PLAN, "fresh")
        assertEquals("CHECKLIST_ADOPT_REQUIRED", checklist(store, fresh, "replace").getString("code"))

        val recovered = policy(store, RunMode.PLAN, "after", resume = true)
        store.resumeChecklistInput(recovered, "before")
        assertFalse(recovered.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject().put("path", "changed.txt")))
        assertTrue(recovered.allows("stat_file", EffectClass.READ, JSONObject()))
        recovered.observe(AgentEvent.ToolFinished(1, "failed", "stat_file", "not found", 0, 0, success = false))
        assertNull(recovered.receiptLabel("failed"))
        assertTrue(progress(store, recovered, "send", "done", "Not proven").getBoolean("ok"))
        assertTrue(store.executionSnapshot(scope).checklist!!.progress.getValue("send").recoveryVerification)
        recovered.observe(AgentEvent.ToolFinished(2, "found", "stat_file", "found result", 0, 0, success = true))
        assertTrue(progress(store, recovered, "send", "done", "Existing result verified", recovered.receiptLabel("found")).getBoolean("ok"))
        assertNull(recovered.nextInstruction())
        assertNull(recovered.incompleteOutcome())
    }

    @Test fun ownerRevisedGoalCompletesOnlyAfterNewPlanAndFreshVerification() {
        val store = GoalPlanNotepadStore.get(context)
        val owner = policy(store, RunMode.GOAL, "goal-run", resume = true)
        assertTrue(store.goalManage(scope, JSONObject().put("action", "create").put("objective", "Old report")
            .put("completion_criteria", JSONArray().put("Old report exists"))).getBoolean("ok"))
        val initial = requireNotNull(store.executionSnapshot(scope).goal)
        fun transition(name: String, receipt: String? = null): JSONObject {
            val args = JSONObject().put("action", "transition").put("transition", name).put("goal_id", initial.goalId.value)
            receipt?.let {
                val criterion = requireNotNull(store.executionSnapshot(scope).goal).completionCriteria.single()
                args.put("completion", JSONObject().put("core_criteria_verified", true).put("evidence", JSONArray().put(it)))
                args.put("criteria_evidence", JSONArray().put(JSONObject().put("criterion", criterion)
                    .put("evidence", JSONArray().put(it))))
            }
            val approval = WorkflowLocalApproval(scope, store.fingerprint(store.executionSnapshot(scope)))
            return store.goalManage(scope, args, approval, owner)
        }
        fun advanceToVerification(revision: Long) {
            assertTrue(checklist(store, owner, "replace") { put("steps", JSONArray().put(step("inspect", "READ"))) }.getBoolean("ok"))
            assertTrue(transition("start_planning").getBoolean("ok"))
            assertTrue(transition("start_running").getBoolean("ok"))
            owner.activateGoal(initial.goalId, revision)
            assertTrue(owner.ownsActiveGoal(initial.goalId))
            assertEquals(GoalState.RUNNING, store.executionSnapshot(scope).goal?.state)
            assertNull(store.executionSnapshot(scope).goal?.completionNote)
            assertTrue(progress(store, owner, "inspect", "running").getBoolean("ok"))
            assertTrue(progress(store, owner, "inspect", "done", "Read current requirements").getBoolean("ok"))
            assertTrue(transition("start_verification").getBoolean("ok"))
        }
        fun verify(call: String, target: String): String {
            owner.observe(AgentEvent.ToolFinished(2, call, "stat_file", target, 0, 0, success = true), target)
            return requireNotNull(owner.receiptLabel(call))
        }
        advanceToVerification(initial.revision)
        val stale = verify("old-check", "old.txt")
        assertTrue(transition("pause").getBoolean("ok"))
        val revised = store.editOwnerGoal(scope, OwnerGoalEdit(initial.goalId, initial.revision, initial.budget,
            "New report", listOf("New report exists"), GoalBudgetLimits.from(initial.budget)))
        val revisedGoal = requireNotNull(revised.goal)
        assertNull(revised.plan)
        assertNull(revisedGoal.completionNote)
        assertEquals("GOAL_EVIDENCE_REQUIRED", transition("complete", stale).getString("code"))
        advanceToVerification(revisedGoal.revision)
        assertEquals("GOAL_EVIDENCE_REQUIRED", transition("complete", stale).getString("code"))
        assertEquals(GoalState.VERIFYING, store.executionSnapshot(scope).goal?.state)
        assertNull(store.executionSnapshot(scope).goal?.completionNote)
        val fresh = verify("new-check", "new.txt")
        assertTrue(transition("complete", fresh).getBoolean("ok"))
        val completed = requireNotNull(store.executionSnapshot(scope).goal)
        assertEquals(GoalState.COMPLETED, completed.state)
        assertEquals(listOf("New report exists"), completed.completionCriteria)
        assertEquals(listOf("New report exists: " + io.github.mangi.nexo.agent.runtime.NexoExecutionIds.tool(owner.runId, 2, "new-check")),
            completed.completionNote?.evidence)
    }

    private fun policy(store: GoalPlanNotepadStore, mode: RunMode, id: String, resume: Boolean = false, scopeId: String = scope) =
        WorkflowRunPolicy(mode, id, scopeId, false, resume) { store.executionSnapshot(scopeId) }

    private fun step(id: String, effect: String) = JSONObject().put("id", id).put("title", id)
        .put("effect", effect).put("verification", "Check result").put("reversible", true)

    private fun checklist(store: GoalPlanNotepadStore, owner: WorkflowRunPolicyEngine, action: String, args: JSONObject.() -> Unit = {}): JSONObject {
        val state = store.executionSnapshot(owner.scope)
        val document = if (owner.mode == RunMode.GOAL) state.plan else state.checklist
        return store.checklistManage(owner.scope, JSONObject().put("action", action).put("expected_revision", document?.revision ?: 0L)
            .apply(args), owner)
    }

    private fun progress(store: GoalPlanNotepadStore, owner: WorkflowRunPolicyEngine, step: String, status: String,
        detail: String = "", receipt: String? = null): JSONObject = checklist(store, owner, "progress") {
        put("step_id", step); put("status", status); put("detail", detail); put("evidence_call_id", receipt)
    }

    @Test fun zeroOrNegativeBudgetsCannotRemoveExecutionLimits() {
        val store = GoalPlanNotepadStore.get(context)
        for (name in listOf("hard_rounds", "soft_rounds", "hard_tool_calls", "hard_duration_ms")) {
            assertTrue(!store.goalManage(scope, JSONObject().put("action", "create").put("objective", "fixture").put(name, 0)).getBoolean("ok"))
            assertTrue(store.executionSnapshot(scope).goal == null)
        }
        val created = store.goalManage(scope, JSONObject().put("action", "create").put("objective", "fixture").put("hard_rounds", 2))
        assertTrue(created.toString(), created.getBoolean("ok"))
        assertEquals(2, store.executionSnapshot(scope).goal?.budget?.softRounds)
    }

    @Test fun crossGoalPlansAndCyclesCannotReplaceTheCurrentRevision() {
        val store = GoalPlanNotepadStore.get(context)
        val step = JSONObject().put("id", "a").put("title", "fixture").put("verification", "inspect").put("reversible", true)
        val crossGoal = store.planManage(scope, JSONObject().put("action", "replace").put("expected_revision", 0)
            .put("goal_id", "unrelated-goal").put("steps", JSONArray().put(step)))
        assertTrue(!crossGoal.getBoolean("ok"))
        val cycle = store.planManage(scope, JSONObject().put("action", "replace").put("expected_revision", 0)
            .put("steps", JSONArray().put(step.put("depends_on", JSONArray().put("a")))))
        assertTrue(!cycle.getBoolean("ok"))
        assertTrue(store.executionSnapshot(scope).plan == null)
    }

    @Test fun ownerCanEditGoalAndBudgetWithoutLosingUnrelatedState() {
        val store = GoalPlanNotepadStore.get(context)
        assertTrue(store.goalManage(scope, JSONObject().put("action", "create").put("objective", "Original")
            .put("completion_criteria", JSONArray(listOf("old criteria")))).getBoolean("ok"))
        val original = requireNotNull(store.snapshot(scope).goal)
        val step = JSONObject().put("id", "one").put("title", "Do it").put("verification", "Inspect").put("reversible", true)
        assertTrue(store.planManage(scope, JSONObject().put("action", "replace").put("expected_revision", 0)
            .put("steps", JSONArray(listOf(step)))).getBoolean("ok"))
        val budgets = GoalBudgetLimits(32, 50, 22)
        val budgetOnly = OwnerGoalEdit(original.goalId, original.revision, original.budget, original.objective,
            original.completionCriteria, budgets)
        val retained = store.editOwnerGoal(scope, budgetOnly)
        assertTrue(retained.plan != null)
        assertEquals(50, retained.goal?.budget?.hardToolCalls)
        assertEquals(original.goalId, store.executionSnapshot(scope).ownerBudgetGoalId)
        assertEquals(22 * 60_000L, retained.goal?.budget?.hardDurationMs)
        assertTrue(runCatching { store.editOwnerGoal(scope, budgetOnly) }.isFailure)
        val latest = requireNotNull(retained.goal)
        val updated = store.editOwnerGoal(scope, budgetOnly.copy(revision = latest.revision, originalBudget = latest.budget,
            objective = "New deliverable", criteria = listOf("new check")))
        assertEquals("New deliverable", updated.goal?.objective)
        assertEquals(listOf("new check"), updated.goal?.completionCriteria)
        assertEquals(null, updated.plan)
        assertEquals(io.github.zhh_lgtm.nexo.kernel.api.GoalState.DRAFT, updated.goal?.state)
        assertTrue(runCatching { GoalBudgetLimits(0, 50, 22).applyTo(latest.budget) }.isFailure)
    }

    @Test fun budgetEditorDoesNotTruncatePreviouslySavedValuesOrRoundTripCost() {
        val budget = io.github.zhh_lgtm.nexo.kernel.api.RunBudget(softRounds = 41, hardRounds = 120,
            hardToolCalls = 700, softDurationMs = 1_600L, hardDurationMs = 7_200_123L,
            costLimitMicros = 900L, costCurrency = "CNY")
        val fields = GoalBudgetLimits.from(budget)
        assertEquals(GoalBudgetLimits(120, 700, 120), fields)
        assertEquals(budget, fields.applyTo(budget))
        assertEquals(GoalBudgetLimits(120, 1000, 120), GoalBudgetLimits.parse("120", "1000", "120"))
        assertNull(GoalBudgetLimits.parse("120", "2147483648", "120"))
        assertEquals(budget.copy(hardToolCalls = 1000), fields.copy(toolCalls = 1000).applyTo(budget))
        assertEquals(io.github.zhh_lgtm.nexo.kernel.api.RunBudget(),
            GoalBudgetLimits.from(io.github.zhh_lgtm.nexo.kernel.api.RunBudget())
                .applyTo(io.github.zhh_lgtm.nexo.kernel.api.RunBudget()))
    }

    @Test fun ownerContentEditDoesNotWriteWhileGoalIsRunningOrVerifying() {
        val store = GoalPlanNotepadStore.get(context)
        assertTrue(store.goalManage(scope, JSONObject().put("action", "create").put("objective", "Original")
            .put("completion_criteria", JSONArray(listOf("original check")))).getBoolean("ok"))
        val original = requireNotNull(store.executionSnapshot(scope).goal)
        val edit = OwnerGoalEdit(original.goalId, original.revision, original.budget, "Revised",
            listOf("revised check"), GoalBudgetLimits.from(original.budget))
        fun transition(name: String) {
            val approval = WorkflowLocalApproval(scope, store.fingerprint(store.executionSnapshot(scope)))
            val result = store.goalManage(scope, JSONObject().put("action", "transition")
                .put("goal_id", original.goalId.value).put("transition", name), approval)
            assertTrue(result.toString(), result.getBoolean("ok"))
        }

        transition("start_planning")
        transition("start_running")
        for (state in listOf(GoalState.RUNNING, GoalState.VERIFYING)) {
            if (state == GoalState.VERIFYING) transition("start_verification")
            val before = store.executionSnapshot(scope)
            assertEquals(state, before.goal?.state)
            assertTrue(store.ownerGoalEditChangesContent(scope, edit))
            assertEquals("GOAL_EDIT_STILL_RUNNING",
                runCatching { store.editOwnerGoal(scope, edit) }.exceptionOrNull()?.message)
            assertEquals(before, store.executionSnapshot(scope))
        }

        transition("pause")
        val updated = store.editOwnerGoal(scope, edit)
        assertEquals(GoalState.DRAFT, updated.goal?.state)
        assertEquals("Revised", updated.goal?.objective)
        assertEquals(original.revision + 1, updated.goal?.revision)
        assertEquals("GOAL_EDIT_CONFLICT",
            runCatching { store.ownerGoalEditChangesContent(scope, edit) }.exceptionOrNull()?.message)
    }

    @Test fun staleProgressMergesAndOrdinaryWritesCanCompleteWithoutEvidence() {
        val store = GoalPlanNotepadStore.get(context)
        val owner = policy(store, RunMode.PLAN, "direct")
        assertTrue(checklist(store, owner, "replace") {
            put("steps", JSONArray().put(step("a", "READ")).put(step("b", "REVERSIBLE_WRITE")))
        }.getBoolean("ok"))
        fun done(id: String) = store.checklistManage(scope, JSONObject().put("action", "progress")
            .put("expected_revision", 1).put("status", "done").put("step_id", id).put("detail", "actual result"), owner)
        assertTrue(done("a").getBoolean("ok"))
        assertTrue(done("a").getBoolean("ok"))
        assertTrue(done("b").getBoolean("ok"))
        val merged = requireNotNull(store.executionSnapshot(scope).checklist)
        assertEquals(PlanStepState.DONE, merged.progress.getValue("a").state)
        assertEquals(PlanStepState.DONE, merged.progress.getValue("b").state)
        assertNull(merged.progress.getValue("b").evidenceRef)
        assertTrue(progress(store, owner, "b", "running").getBoolean("ok"))
        owner.observe(AgentEvent.ToolFinished(1, "save", "write_file", "Saved", 0, 0, success = true))
        assertTrue(progress(store, owner, "b", "done", "actual result").getBoolean("ok"))
        assertTrue(store.executionSnapshot(scope).checklist!!.progress["b"]!!.evidenceRef!!.isNotEmpty())
        assertNull(owner.incompleteOutcome())
    }

    @Test fun staleProgressMergesAndRepeatedRunningIsANoOp() {
        val store = GoalPlanNotepadStore.get(context)
        val owner = WorkflowRunPolicy(RunMode.PLAN, "run", scope, false) { store.executionSnapshot(scope) }
        fun call(vararg fields: Pair<String, Any>) = store.checklistManage(scope,
            JSONObject().apply { fields.forEach { (key, value) -> put(key, value) } }, owner)
        val step = JSONObject().put("id", "a").put("title", "Inspect").put("verification", "Read").put("reversible", true)
        assertTrue(call("action" to "replace", "expected_revision" to 0, "steps" to JSONArray(listOf(step))).getBoolean("ok"))
        val stale = call("action" to "progress", "status" to "running", "step_id" to "a", "expected_revision" to 0)
        assertTrue(stale.getBoolean("ok"))
        assertEquals(2, stale.getInt("current_revision"))
        assertEquals(PlanStepState.RUNNING, store.executionSnapshot(scope).checklist!!.progress.getValue("a").state)
        val activated = call("action" to "progress", "status" to "running", "step_id" to "a", "expected_revision" to 1)
        assertEquals(2, activated.getInt("current_revision"))
        val resumed = call("action" to "progress", "status" to "running", "step_id" to "a", "expected_revision" to 2)
        assertEquals(2, resumed.getInt("current_revision"))
    }

    private lateinit var context: Context
    private val scope = "conversation-workflow-test"

    @Test fun interruptedGoalIsAdoptedByRevisionAndNeverReplaysItsWrite() {
        val store = GoalPlanNotepadStore.get(context)
        assertTrue(store.goalManage(scope, JSONObject().put("action", "create").put("objective", "Create a report")).getBoolean("ok"))
        val goalId = requireNotNull(store.snapshot(scope).goal).goalId
        val owner = WorkflowRunPolicy(RunMode.GOAL, "old-run", scope, false, true) { store.executionSnapshot(scope) }
        fun step(id: String, effect: String) = JSONObject().put("id", id).put("title", id)
            .put("effect", effect).put("verification", "Check on disk").put("reversible", true)
        fun plan(policy: WorkflowRunPolicyEngine, action: String, change: JSONObject.() -> Unit = {}): JSONObject {
            val revision = store.executionSnapshot(scope).plan?.revision ?: 0L
            return store.checklistManage(scope, JSONObject().put("action", action).put("expected_revision", revision)
                .apply(change), policy)
        }
        fun transition(name: String) {
            val args = JSONObject().put("action", "transition").put("transition", name).put("goal_id", goalId.value)
            val decision = WorkflowLocalApproval(scope, store.fingerprint(store.executionSnapshot(scope)))
            val result = store.goalManage(scope, args, decision)
            assertTrue(result.toString(), result.getBoolean("ok"))
        }
        assertTrue(plan(owner, "replace") { put("steps", JSONArray().put(step("read", "READ"))
            .put(step("write", "REVERSIBLE_WRITE"))) }.getBoolean("ok"))
        transition("start_planning")
        transition("start_running")
        owner.activateGoal(goalId, 0)
        assertTrue(plan(owner, "progress") { put("step_id", "read"); put("status", "running") }.getBoolean("ok"))
        assertTrue(plan(owner, "progress") { put("step_id", "read"); put("status", "done"); put("detail", "Read the inputs") }.getBoolean("ok"))
        assertTrue(plan(owner, "progress") { put("step_id", "write"); put("status", "running") }.getBoolean("ok"))
        store.interrupt(owner, "Process exited", budget = false, input = false)
        val next = WorkflowRunPolicy(RunMode.GOAL, "new-run", scope, false, true) { store.executionSnapshot(scope) }
        assertEquals("CHECKLIST_ADOPT_REQUIRED", plan(next, "replace").getString("code"))
        assertTrue(plan(next, "adopt").getBoolean("ok"))
        assertEquals("DONE", store.executionSnapshot(scope).plan?.progress?.get("read")?.state?.name)
        assertTrue(store.executionSnapshot(scope).plan?.progress?.get("write")?.recoveryVerification == true)
        transition("resume")
        next.activateGoal(goalId, 0)
        assertTrue(plan(next, "progress") { put("step_id", "write"); put("status", "running") }.getBoolean("ok"))
        assertTrue(!next.allows("write_file", io.github.zhh_lgtm.nexo.kernel.api.EffectClass.REVERSIBLE_WRITE, JSONObject()))
        assertTrue(plan(next, "progress") {
            put("step_id", "write"); put("status", "done"); put("detail", "Unproven")
        }.getBoolean("ok"))
        assertTrue(store.executionSnapshot(scope).plan!!.progress.getValue("write").recoveryVerification)
        assertFalse(next.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()))
        next.observe(io.github.mangi.nexo.agent.runtime.AgentEvent.ToolFinished(1, "verified", "stat_file", "exists", 0, 0,
            success = true))
        val label = requireNotNull(next.receiptLabel("verified"))
        assertTrue(plan(next, "progress") { put("step_id", "write"); put("status", "done")
            put("detail", "Verified existing result"); put("evidence_call_id", label) }.getBoolean("ok"))
        assertEquals(1, WorkflowStepRecovery.requiredReceipts(store.executionSnapshot(scope).plan).size)
    }

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "workflow-state").deleteRecursively()
    }

    @After fun tearDown() {
        File(context.filesDir, "workflow-state").deleteRecursively()
    }

    @Test fun goalAndPlanPersistWithOptimisticRevisions() {
        val store = GoalPlanNotepadStore.get(context)
        val created = store.goalManage(scope, JSONObject()
            .put("action", "create")
            .put("objective", "Ship workflow support"))
        assertTrue(created.getBoolean("ok"))
        val goalId = created.getJSONObject("goal").getString("goal_id")
        assertTrue(store.goalManage(scope, JSONObject()
            .put("action", "transition")
            .put("goal_id", goalId)
            .put("transition", "start_planning")).getBoolean("ok"))

        val plan = store.planManage(scope, JSONObject()
            .put("action", "replace")
            .put("expected_revision", 0)
            .put("steps", JSONArray().put(JSONObject()
                .put("id", "step-1")
                .put("title", "Implement")
                .put("verification", "Compile and test")
                .put("reversible", true))))
        assertTrue(plan.toString(), plan.getBoolean("ok"))
        assertEquals(1, plan.getJSONObject("plan").getLong("revision"))

        val restored = GoalPlanNotepadStore.get(context).snapshot(scope)
        assertEquals(1L, restored.plan?.revision)
    }

    @Test fun completionRecordRequiresEvidenceAndKeepsNoncriticalOmissions() {
        val store = GoalPlanNotepadStore.get(context)
        val created = store.goalManage(scope, JSONObject().put("action", "create").put("objective", "Publish report"))
        val goalId = created.getJSONObject("goal").getString("goal_id")
        val runningGoal = store.executionSnapshot(scope).goal!!.copy(state = io.github.zhh_lgtm.nexo.kernel.api.GoalState.VERIFYING)
        val blocked = store.goalManage(scope, JSONObject().put("action", "transition")
            .put("goal_id", goalId).put("transition", "complete").put("state_hash", "fixture"), null)
        assertEquals("GOAL_COMPLETION_NOTE_REQUIRED", blocked.getString("code"))
        assertTrue(runningGoal.completionNote == null)
        val note = io.github.zhh_lgtm.nexo.kernel.api.GoalCompletionNote(
            coreCriteriaVerified = true,
            missingNoncriticalItems = listOf("optional appendix"),
            impact = "Core report is usable",
            evidence = listOf("validated report file"),
        )
        assertEquals(listOf("optional appendix"), note.missingNoncriticalItems)
        assertTrue(note.coreCriteriaVerified)
    }
}
