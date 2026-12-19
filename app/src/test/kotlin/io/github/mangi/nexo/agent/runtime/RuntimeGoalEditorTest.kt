package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.SystemClock
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.workflow.GoalBudgetLimits
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeGoalEditorTest {
    private val scope = "owner-conversation"
    private val runs = RuntimeRunRegistry<RuntimeServiceRun>()
    private val store = GoalPlanNotepadStore.get(RuntimeEnvironment.getApplication())

    @Test fun waitsForTerminalAndFreezesOnlyTheEditedConversation() {
        val edit = newEdit()
        val running = admit("old", scope)
        val stopRequested = CountDownLatch(1)
        val editor = editor(settled = { session, drained ->
            assertEquals(NexoRunMapper.canonicalSessionId(scope), session)
            assertEquals(listOf(NexoRunMapper.canonicalRunId("old")), drained)
            assertRejected("during-check")
        }, cancel = {
            assertSame(running, it)
            it.session.controller.cancel()
            stopRequested.countDown()
        })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val saved = worker.submit { editor.save(request(edit, "old")) }
            assertTrue(stopRequested.await(5, TimeUnit.SECONDS))
            assertRejected("during-stop")
            assertEquals("other", admit("other", "other-conversation").runId)
            assertEquals("Original", store.snapshot(scope).goal?.objective)
            assertFalse(saved.isDone)
            runs.finish(running.runId, running.session)
            saved.get(5, TimeUnit.SECONDS)
            assertEquals("Revised", store.snapshot(scope).goal?.objective)
            assertEquals(edit.revision + 1, store.snapshot(scope).goal?.revision)
            assertEquals("next", admit("next", scope).runId)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun unknownOldEffectLeavesVersionUntouchedAndReleasesAdmission() {
        val edit = newEdit()
        val run = admit("old", scope)
        val editor = editor(settled = { _, _ -> error(RuntimeGoalEditCommand.REVIEW_REQUIRED) },
            cancel = { runs.finish(it.runId, it.session) })
        assertFailure(RuntimeGoalEditCommand.REVIEW_REQUIRED) { editor.save(request(edit, run.runId)) }
        assertEquals(edit.revision, store.snapshot(scope).goal?.revision)
        assertEquals("next", admit("next", scope).runId)
    }

    @Test fun staleOrMisboundEditDoesNotStopAnotherRun() {
        val edit = newEdit()
        val run = admit("old", scope)
        val editor = editor()
        assertFailure(RuntimeGoalEditCommand.BUSY) { editor.save(request(edit, "different")) }
        assertFailure("GOAL_EDIT_CONFLICT") { editor.save(request(edit.copy(revision = edit.revision + 1), run.runId)) }
        assertFalse(run.session.controller.isCancelled)
        assertTrue(runs.contains(run))
    }

    @Test fun versionChangeDuringSettlementFailsTheFinalCompareAndSwap() {
        val edit = newEdit()
        val editor = editor(settled = { _, _ -> store.editOwnerGoal(scope, edit.copy(objective = "Another edit")) })
        assertFailure("GOAL_EDIT_CONFLICT") { editor.save(request(edit)) }
        assertEquals("Another edit", store.snapshot(scope).goal?.objective)
    }

    @Test fun noChangeDoesNotDrainAndAnExpiredCommandCannotWrite() {
        val edit = newEdit()
        val run = admit("old", scope)
        editor().save(request(edit.copy(objective = "Original"), run.runId))
        assertFalse(run.session.controller.isCancelled)
        runs.finish(run.runId, run.session)
        val stale = request(edit).copy(deadline = SystemClock.elapsedRealtime())
        assertFailure(RuntimeGoalEditCommand.BUSY) { editor().save(stale) }
        val pending = request(edit)
        val delayed = editor(settled = { _, _ -> ShadowSystemClock.advanceBy(Duration.ofSeconds(13)) })
        assertFailure(RuntimeGoalEditCommand.BUSY) { delayed.save(pending) }
        assertEquals(edit.revision, store.snapshot(scope).goal?.revision)
    }

    @Test fun checksDeadlineAgainBeforeReplacingTheStoredRevision() {
        val edit = newEdit()
        var checks = 0
        val editor = editor(settled = { _, _ -> }, canCommit = { ++checks < 5 })
        assertFailure(RuntimeGoalEditCommand.BUSY) { editor.save(request(edit)) }
        assertEquals(5, checks)
        assertEquals(edit.revision, store.snapshot(scope).goal?.revision)
    }

    @Test fun commandPreservesNullableLimitsAndExactPrice() {
        val edit = newEdit().copy(originalBudget = RunBudget(hardDurationMs = 601_555, costLimitMicros = 30_000_001,
            costCurrency = "CNY"))
        val data = RuntimeGoalEditCommand.encode(scope, null, edit, "request")
        val decoded = RuntimeGoalEditCommand.decode(data)
        assertEquals(scope, decoded.conversationId)
        assertNull(decoded.expectedRunId)
        assertEquals(edit, decoded.edit)
        assertTrue(decoded.remainingMs() in 1..RuntimeGoalEditCommand.TIMEOUT_MS)
    }

    private fun newEdit(): OwnerGoalEdit {
        assertTrue(store.goalManage(scope, JSONObject().put("action", "create").put("objective", "Original")
            .put("completion_criteria", JSONArray(listOf("Check")))).getBoolean("ok"))
        val goal = requireNotNull(store.snapshot(scope).goal)
        return OwnerGoalEdit(goal.goalId, goal.revision, goal.budget, "Revised", goal.completionCriteria,
            GoalBudgetLimits.from(goal.budget))
    }

    private fun editor(settled: (SessionId, Collection<RunId>) -> Unit = { _, _ -> error("Unexpected ledger check") },
        cancel: (RuntimeServiceRun) -> Unit = { error("Should not stop a run") }, canCommit: () -> Boolean = { true }) =
        RuntimeGoalEditor(runs::reserveGoalEdit, store, settled, cancel, canCommit)

    private fun request(edit: OwnerGoalEdit, expectedRunId: String? = null) = RuntimeGoalEditCommand.Request(
        scope, expectedRunId, edit, SystemClock.elapsedRealtime() + RuntimeGoalEditCommand.TIMEOUT_MS)

    private fun wire(id: String, conversation: String) = AgentRuntimeWire.RunRequest(
        runId = id, prompt = "test", config = ModelConfig(baseUrl = "https://example.invalid",
            apiKey = "test-key", model = "test-model", systemPrompt = ""), images = emptyList(),
        handoff = AgentRuntimeWire.EntryHandoff(id, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, conversation),
    )

    private fun admit(id: String, conversation: String): RuntimeServiceRun {
        val wire = wire(id, conversation)
        return (runs.admit(wire) { RuntimeServiceRun(wire, AgentRuntimeSession(id, AgentRunController())) }
            as RuntimeRunRegistry.Admission.Accepted).run
    }

    private fun assertRejected(id: String) {
        val outcome = runs.admit(wire(id, scope)) { error("Should not admit a run while saving") }
        assertEquals("GOAL_EDIT_IN_PROGRESS", (outcome as RuntimeRunRegistry.Admission.Rejected).code)
    }

    private fun assertFailure(code: String, block: () -> Unit) {
        assertEquals(code, assertThrows(IllegalStateException::class.java) { block() }.message)
    }
}
