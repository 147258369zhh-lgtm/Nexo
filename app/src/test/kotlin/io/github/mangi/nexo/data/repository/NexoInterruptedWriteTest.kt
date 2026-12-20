package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoExecutionIds
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoInterruptedWriteTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After fun close() {
        NexoExecutionStore.closeForTests()
        io.github.mangi.nexo.data.db.NexoDatabase.closeForTests()
    }

    private fun start(store: NexoExecutionStore, runId: String, parent: RunId? = null): RunRequest {
        val request = RunRequest(RunId(runId), RunSource.CHAT, RunMode.CHAT, HostId("native-android"),
            sessionId = SessionId("session-$runId"), parentRunId = parent)
        store.create(request, 1)
        store.append(request.runId, ExecutionFact("admitted", RunEventType.RUN_ADMITTED, 2, state = RunState.ADMITTED))
        store.append(request.runId, ExecutionFact("started", RunEventType.RUN_STARTED, 3, state = RunState.RUNNING))
        return request
    }

    private fun itemId(runId: String, key: String) = ItemId(NexoExecutionIds.item(RunId(runId), key))

    private fun startTool(store: NexoExecutionStore, runId: String, tool: String, item: ItemId, now: Long = 4) {
        store.append(RunId(runId), ExecutionFact("tool:start:${item.value}", RunEventType.TOOL_ITEM_STARTED, now,
            turnId = TurnId("turn-1"), itemId = item, toolName = tool))
    }

    @Test fun coldStartInterruptsAbandonedRunsAndPreservesWriteReview() {
        val store = NexoExecutionStore.get(context)
        val live = start(store, "recovery-live").runId
        val running = start(store, "recovery-running").runId
        val verifying = start(store, "recovery-verifying").runId
        val item = itemId(verifying.value, "tool:write")
        startTool(store, verifying.value, "write_file", item)
        store.append(verifying, ExecutionFact("tool:unknown", RunEventType.TOOL_ITEM_COMPLETED, 5,
            turnId = TurnId("turn-1"), itemId = item, state = RunState.VERIFYING,
            toolName = "write_file", errorCode = "EFFECT_REVIEW_REQUIRED"))

        store.reconcileAbandonedRuns(10, setOf(live))
        assertEquals(RunState.RUNNING, store.find(live)?.state)
        assertEquals(RunState.INTERRUPTED, store.find(running)?.state)
        assertEquals(RunState.INTERRUPTED, store.find(verifying)?.state)
        assertEquals(1, store.pendingEffectReviewCount(verifying))
        assertEquals(1, store.timeline(verifying).count { it.fact.type == RunEventType.TOOL_ITEM_STARTED })
        val timeline = store.timeline(verifying)
        store.reconcileAbandonedRuns(11, setOf(live))
        assertEquals(timeline, store.timeline(verifying))
    }

    @Test fun cancelledWriteWithoutReceiptRequiresExplicitReviewBeforeGoalEdit() = runBlocking {
        val store = NexoExecutionStore.get(context)
        val id = "cancel-before-receipt"
        val session = SessionId("cancel-before-receipt-session")
        val request = RunRequest(RunId(id), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), sessionId = session)
        val recorder = NexoExecutionRecorder(store, request)
        recorder.start()
        recorder.record(AgentEvent.ToolStarted(1, "call", "write_file", "PRIVATE_ARGUMENT"))
        recorder.finish(AgentRuntimeWire.RunResult(id, true, "done"), cancelled = true)

        val run = request.runId
        val events = store.timeline(run)
        assertEquals(RunEventType.RUN_CANCELLED, events.last().event.type)
        assertEquals(events.last().event.sequence, store.find(run)?.lastSequence)
        val unknown = events.single { it.fact.type == RunEventType.TOOL_ITEM_COMPLETED }
        assertNull(unknown.fact.success)
        assertEquals("EFFECT_REVIEW_REQUIRED", unknown.fact.errorCode)
        val item = checkNotNull(unknown.fact.itemId)
        val details = NexoExecutionDetails(context)
        assertTrue(details.read(item.value)!!.effectReview!!.pending)
        assertEquals(1, store.pendingEffectReviewCount(run))
        assertThrows(IllegalStateException::class.java) { store.requireGoalEditSettled(session, listOf(run)) }
        assertEquals(0, store.reconcileAbandonedToolEffects(10))
        assertEquals(events, store.timeline(run))

        assertTrue(details.resolveEffectReview(item.value, EffectReviewDecision.ACKNOWLEDGED))
        assertTrue(details.resolveEffectReview(item.value, EffectReviewDecision.ACKNOWLEDGED))
        assertEquals(EffectReviewDecision.ACKNOWLEDGED, details.read(item.value)!!.effectReview!!.decision)
        assertEquals(0, store.pendingEffectReviewCount(run))
        store.requireGoalEditSettled(session, listOf(run))
        assertThrows(IllegalStateException::class.java) {
            store.requireGoalEditSettled(session, listOf(run), requiredToolReceipts = setOf(item.value))
        }
        assertEquals(RunState.CANCELLED, store.find(run)?.state)
        assertEquals(1, store.timeline(run).count { it.fact.type == RunEventType.TOOL_ITEM_STARTED })
        assertEquals(1, store.timeline(run).count { it.fact.type == RunEventType.TOOL_EFFECT_REVIEW_RESOLVED })
    }

    @Test fun legacyTerminalWriteRequiresRecoveryAndCannotAcceptAnUntrustedReceipt() {
        val store = NexoExecutionStore.get(context)
        for (state in listOf(RunState.FAILED, RunState.INTERRUPTED)) {
            val id = "old-${state.name}"
            val run = start(store, id).runId
            val item = itemId(id, "tool:1:call")
            startTool(store, id, "write_file", item)
            startTool(store, id, "read_file", itemId(id, "tool:1:read"))
            // Recreate a legacy terminal event and projection that predate the synthetic receipt.
            store.writableDatabase.execSQL(
                """INSERT INTO execution_events(run_id,sequence,event_id,fact_key,type,state,created_at)
                   VALUES (?,5,?,'run:terminal',?,?,7)""",
                arrayOf(id, "terminal-$id", "RUN_${state.name}", state.name),
            )
            store.writableDatabase.execSQL(
                "UPDATE execution_runs SET state=?, last_sequence=5, updated_at=7 WHERE run_id=?", arrayOf(state.name, id),
            )
            store.writableDatabase.execSQL("UPDATE execution_items SET state='INTERRUPTED' WHERE run_id=?", arrayOf(id))
            val forged = ExecutionFact("external", RunEventType.TOOL_ITEM_COMPLETED, 8,
                turnId = TurnId("turn-1"), itemId = item, state = state, toolName = "write_file",
                errorCode = "EFFECT_REVIEW_REQUIRED")
            assertThrows(IllegalStateException::class.java) { store.append(run, forged) }
            store.reconcileAbandonedRuns(9, setOf(run))
            assertTrue(store.timeline(run).none { it.fact.type == RunEventType.TOOL_ITEM_COMPLETED })
            store.reconcileAbandonedRuns(10, emptySet())
            assertEquals(0, store.reconcileAbandonedToolEffects(11))
            val unknown = store.timeline(run).single { it.fact.type == RunEventType.TOOL_ITEM_COMPLETED }
            assertEquals(item, unknown.fact.itemId)
            assertNull(unknown.fact.success)
            assertEquals(7L, store.find(run)?.updatedAt)
            assertEquals(1, store.pendingEffectReviewCount(run))
            store.resolveEffectReview(item, EffectReviewDecision.CANCELLED, 12)
            assertEquals(state, store.find(run)?.state)
            assertEquals(0, store.pendingEffectReviewCount(run))
        }
    }

    @Test fun invalidProjectionRollsBackSyntheticReceiptAndTerminationTogether() {
        val store = NexoExecutionStore.get(context)
        val id = "cancel-rollback"
        val run = start(store, id).runId
        val item = itemId(id, "tool:1:call")
        startTool(store, id, "write_file", item)
        val before = store.timeline(run)
        store.writableDatabase.execSQL("""CREATE TRIGGER ignore_review BEFORE UPDATE ON execution_items
            WHEN NEW.state='VERIFYING' BEGIN SELECT RAISE(IGNORE); END""")
        val cancel = ExecutionFact("cancel", RunEventType.RUN_CANCELLED, 6, state = RunState.CANCELLED)
        assertThrows(IllegalStateException::class.java) { store.append(run, cancel) }
        assertEquals(before, store.timeline(run))
        assertEquals(RunState.RUNNING, store.find(run)?.state)
        store.writableDatabase.execSQL("DROP TRIGGER ignore_review")
        val committed = store.append(run, cancel)
        assertEquals(committed, store.append(run, cancel.copy(createdAt = 7)))
        assertEquals(1, store.timeline(run).count { it.fact.type == RunEventType.TOOL_ITEM_COMPLETED })
    }

    @Test fun malformedHistoryCannotSettleOrClearTheEditFence() {
        val store = NexoExecutionStore.get(context)
        val db = store.writableDatabase
        for (id in listOf("reversed", "wrong-turn", "duplicate", "wrong-review")) {
            val run = start(store, id).runId
            val item = itemId(id, "tool:1:call")
            startTool(store, id, "write_file", item)
            store.append(run, ExecutionFact("end", RunEventType.RUN_CANCELLED, 6, state = RunState.CANCELLED))
            when (id) {
                "reversed" -> {
                    db.execSQL("UPDATE execution_events SET sequence=sequence+100 WHERE run_id=? AND item_id=?",
                        arrayOf(id, item.value))
                    db.execSQL("UPDATE execution_events SET sequence=107-sequence WHERE run_id=? AND item_id=?",
                        arrayOf(id, item.value))
                }
                "wrong-turn" -> db.execSQL(
                    "UPDATE execution_events SET turn_id='other' WHERE run_id=? AND type='TOOL_ITEM_COMPLETED'",
                    arrayOf(id),
                )
                "duplicate" -> {
                    db.execSQL("""INSERT INTO execution_events
                        (run_id,sequence,event_id,fact_key,type,created_at,turn_id,item_id,tool_name,success)
                        VALUES (?,6,'duplicate','duplicate','TOOL_ITEM_COMPLETED',7,'turn-1',?,'write_file',1)""",
                        arrayOf(id, item.value))
                    db.execSQL("UPDATE execution_runs SET last_sequence=6 WHERE run_id=?", arrayOf(id))
                }
                "wrong-review" -> {
                    store.resolveEffectReview(item, EffectReviewDecision.ACKNOWLEDGED, 7)
                    db.execSQL("UPDATE execution_events SET turn_id='other' WHERE run_id=? AND type='TOOL_EFFECT_REVIEW_RESOLVED'",
                        arrayOf(id))
                }
            }
            val before = store.timeline(run)
            assertThrows(IllegalStateException::class.java) {
                store.resolveEffectReview(item, EffectReviewDecision.ACKNOWLEDGED, 8)
            }
            assertEquals(before, store.timeline(run))
            assertEquals(1, store.pendingEffectReviewCount(run))
            assertThrows(IllegalStateException::class.java) {
                store.requireGoalEditSettled(SessionId("session-$id"), listOf(run))
            }
        }
    }
}
