package io.github.mangi.nexo.data.repository

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetRequest
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetSettlement
import io.github.zhh_lgtm.nexo.kernel.api.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoGoalEditLedgerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var store: NexoExecutionStore
    private val session = SessionId("owner-session")

    @Before fun reset() {
        DatabaseRegistry.deleteAllForTests(context)
        store = NexoExecutionStore(context)
    }

    @Test fun restartClosesOnlyTheMatchingSettledWorkflowCheckpoint() {
        fun admitted(id: String, target: SessionId = session) = RunId(id).also { run ->
            store.create(RunRequest(run, RunSource.GOAL, RunMode.GOAL, HostId("native-android"), sessionId = target), 1)
            store.append(run, ExecutionFact("admit", RunEventType.RUN_ADMITTED, 2, state = RunState.ADMITTED))
            store.append(run, ExecutionFact("start", RunEventType.RUN_STARTED, 3, state = RunState.RUNNING))
        }
        val old = admitted("checkpoint")
        val active = admitted("continuation")
        val unrelated = admitted("foreign", SessionId("different"))
        val unfinished = admitted("earlier-open")
        startTool(unfinished)
        store.closeSettledWorkflowOrphan(session, unrelated, active, 5)
        store.closeSettledWorkflowOrphan(session, unfinished, active, 5)
        store.closeSettledWorkflowOrphan(session, old, active, 5)
        assertEquals(RunState.INTERRUPTED, store.find(old)?.state)
        assertEquals(RunState.RUNNING, store.find(unfinished)?.state)
        assertEquals(RunState.RUNNING, store.find(unrelated)?.state)
        assertEquals(RunState.RUNNING, store.find(active)?.state)
    }

    @After fun close() { DatabaseRegistry.deleteAllForTests(context) }

    @Test fun cancelledRootWithUnknownEffectBlocksAfterReopenUntilReviewed() {
        val root = start("root")
        val tool = startTool(root)
        finishTool(root, tool, success = null)
        cancel(root)
        NexoExecutionStore.closeForTests()
        store = NexoExecutionStore(context)

        val before = store.timeline(root)
        assertReviewRequired(root)
        assertEquals(before, store.timeline(root)) // Verification does not write, review, or replay.

        store.resolveEffectReview(tool.itemId!!, EffectReviewDecision.ACKNOWLEDGED, 7)
        store.requireGoalEditSettled(session, listOf(root))
        assertEquals(RunState.CANCELLED, store.find(root)?.state)
    }

    @Test fun grandchildWithDerivedSessionBlocksRootUntilItsEffectIsReviewed() {
        val root = start("root")
        val child = start("child", SessionId("child-session"), root)
        val grandchild = start("grandchild", SessionId("grandchild-session"), child)
        val tool = startTool(grandchild)
        finishTool(grandchild, tool, success = null)
        cancel(grandchild)
        cancel(child)
        cancel(root)

        assertReviewRequired(root)
        store.resolveEffectReview(tool.itemId!!, EffectReviewDecision.ACKNOWLEDGED, 7)
        store.requireGoalEditSettled(session, listOf(root, child, grandchild))
    }

    @Test fun olderSameSessionRunBlocksWithOrWithoutNewlyDrainedRun() {
        val older = start("older")
        startTool(older)
        cancel(older)
        val current = start("current", now = 100)
        cancel(current, now = 103)

        assertReviewRequired(current)
        assertReviewRequired()
        assertReviewRequired(excludingRoot = older)
        val continuation = start("continuation", now = 200)
        assertReviewRequired(excludingRoot = continuation)
    }

    @Test fun workflowStartWithoutReceiptBlocksEvenWhenToolReceiptIsKnown() {
        val root = start("root")
        val child = start("child", SessionId("child-session"), root)
        val tool = startTool(child, "notepad_manage")
        startWorkflow(child)
        finishTool(child, tool, success = false)
        cancel(child)
        cancel(root)

        assertReviewRequired(root)
    }

    @Test fun knownReceiptsPassAndUnrelatedFamilyDoesNotBlock() {
        val root = start("root")
        val child = start("child", SessionId("child-session"), root)
        finishTool(root, startTool(root), success = true)
        val workflow = startWorkflow(child)
        store.append(child, workflow.copy(key = "workflow:finish", type = RunEventType.NOTEPAD_UPDATED,
            createdAt = 5, success = true, payloadRef = "nexo-workflow://scope/notepad/1"))
        finishTool(child, startTool(child), success = false)
        cancel(child)
        cancel(root)
        val unrelated = start("other-root", SessionId("other-session"))
        startTool(unrelated)
        cancel(unrelated)

        store.requireGoalEditSettled(session, listOf(root))
        store.requireGoalEditSettled(session, emptyList())
        assertReviewRequired(root, unrelated)
    }

    @Test fun missingAndNonterminalDrainedRunsFailClosed() {
        assertReviewRequired(RunId("missing"))
        val root = start("root")
        assertReviewRequired(root)
    }

    @Test fun nonterminalDescendantBlocksEvenIfRuntimeOnlyReportsTheRoot() {
        val root = start("root")
        val child = start("child", SessionId("child-session"), root)
        cancel(root)
        assertReviewRequired(root)

        cancel(child)
        store.requireGoalEditSettled(session, listOf(root))
    }

    @Test fun unresolvedReadOnlyToolIsNotAnUncertainWrite() {
        val root = start("root")
        startTool(root, "read_file")
        cancel(root)
        store.requireGoalEditSettled(session, listOf(root))
    }

    @Test fun continuationExcludesOnlyItsOwnRootAndCannotClaimItWasDrained() {
        val older = start("older")
        cancel(older)
        val continuation = start("continuation")

        assertReviewRequired()
        store.requireGoalEditSettled(session, listOf(older), excludingRoot = continuation)
        assertReviewRequired(continuation, excludingRoot = continuation)
        assertReviewRequired(excludingRoot = RunId("missing"))

        val child = start("child", SessionId("child-session"), continuation)
        val tool = startTool(child)
        finishTool(child, tool, success = null)
        cancel(child)
        assertReviewRequired(excludingRoot = child)
        assertReviewRequired(excludingRoot = continuation)
    }

    @Test fun openDescendantModelReservationBlocksUntilFailedRequestIsAccountedFor() {
        val root = start("root")
        val child = start("child", SessionId("child-session"), root)
        store.reserveModelRequest(ModelBudgetRequest("model-request", child, "provider", "model", "CHAT"), 4)
        cancel(child)
        cancel(root)

        assertReviewRequired(root)
        store.settleModelRequest(child, ModelBudgetSettlement("model-request", costMicros = null,
            usageComplete = false, successful = false), 7)
        store.requireGoalEditSettled(session, listOf(root))
    }

    @Test fun childAdmittedBeforeItsParentIsDiscoveredOnceTheParentExists() {
        val rootId = RunId("late-parent")
        val child = start("early-child", SessionId("child-session"), rootId)
        startTool(child)
        cancel(child)
        assertReviewRequired(child)
        val root = start(rootId.value)
        cancel(root)
        assertReviewRequired(root)
    }

    @Test fun familyQueryUsesRootParentAndRunIdIndexLookupsInsteadOfScanningAllRuns() {
        val db = store.readableDatabase
        val family = explain(db, NexoExecutionRunLinks.FAMILY_QUERY, session.value)
        assertTrue(family.toString(), family.any { "SEARCH" in it && "execution_run_links_root_session" in it })
        assertTrue(family.toString(), family.any { "SEARCH" in it && "execution_run_links_parent" in it })
        assertTrue(family.toString(), family.any { "SEARCH runs" in it && "run_id=?" in it })
        assertTrue(family.toString(), family.none { it.startsWith("SCAN execution_run_links") || it.startsWith("SCAN runs") || it.startsWith("SCAN child") })
        val receipts = explain(db, NexoExecutionRunLinks.SUCCESSFUL_TOOL_RECEIPTS, "lookup-run")
        assertTrue(receipts.toString(), receipts.any { "SEARCH" in it && "execution_events_successful_tool_receipt" in it })
    }

    @Test fun ambiguousReceiptFromAnotherSessionDoesNotAuthorizeEditing() {
        val owner = start("owner")
        val first = startTool(owner)
        finishTool(owner, first, true)
        cancel(owner)
        val other = start("other", SessionId("outside"))
        store.append(other, first)
        finishTool(other, first, false)
        cancel(other)
        val failure = assertThrows(IllegalStateException::class.java) {
            store.requireGoalEditSettled(session, listOf(owner), requiredToolReceipts = setOf(first.itemId!!.value))
        }
        assertEquals("GOAL_EDIT_EFFECT_REVIEW_REQUIRED", failure.message)
    }

    @Test fun receiptMustBeExactSuccessfulAndFromTerminalFamilyButNotExcludedRoot() {
        val history = start("history")
        val child = start("child", SessionId("child-session"), history)
        val familyReceipt = startTool(child)
        finishTool(child, familyReceipt, success = true)
        val unsuccessful = startTool(history)
        finishTool(history, unsuccessful, success = false)
        cancel(child)
        cancel(history)
        val outside = start("outside", SessionId("other-session"))
        val foreignReceipt = startTool(outside)
        finishTool(outside, foreignReceipt, success = true)
        cancel(outside)
        val continuation = start("continuation")
        val excludedReceipt = startTool(continuation)
        finishTool(continuation, excludedReceipt, success = true)
        val continuationChild = start("continuation-child", SessionId("derived"), continuation)
        val continuationChildReceipt = startTool(continuationChild)
        finishTool(continuationChild, continuationChildReceipt, success = true)
        cancel(continuationChild)

        val allowed = setOf(familyReceipt.itemId!!.value, continuationChildReceipt.itemId!!.value)
        store.requireGoalEditSettled(session, listOf(history), excludingRoot = continuation, requiredToolReceipts = allowed)
        for (wrong in listOf(unsuccessful.itemId!!.value, foreignReceipt.itemId!!.value, excludedReceipt.itemId!!.value,
            familyReceipt.itemId!!.value.uppercase(), "missing")) {
            val failure = assertThrows(IllegalStateException::class.java) {
                store.requireGoalEditSettled(session, emptyList(), excludingRoot = continuation,
                    requiredToolReceipts = allowed + wrong)
            }
            assertEquals("GOAL_EDIT_EFFECT_REVIEW_REQUIRED", failure.message)
        }
    }

    private fun explain(db: SupportSQLiteDatabase, sql: String, arg: String): List<String> =
        db.query("EXPLAIN QUERY PLAN $sql", arrayOf(arg)).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(3)) }
        }

    private fun assertReviewRequired(vararg ids: RunId, excludingRoot: RunId? = null) {
        val failure = assertThrows(IllegalStateException::class.java) {
            store.requireGoalEditSettled(session, ids.toList(), excludingRoot)
        }
        assertEquals("GOAL_EDIT_EFFECT_REVIEW_REQUIRED", failure.message)
    }

    private fun start(id: String, sessionId: SessionId = session, parent: RunId? = null, now: Long = 1): RunId {
        val runId = RunId(id)
        val source = if (parent == null) RunSource.CHAT else RunSource.SUBAGENT
        store.create(RunRequest(runId, source, RunMode.CHAT, HostId("native-android"), sessionId = sessionId,
            parentRunId = parent), now)
        store.append(runId, ExecutionFact("admitted", RunEventType.RUN_ADMITTED, now + 1, state = RunState.ADMITTED))
        store.append(runId, ExecutionFact("started", RunEventType.RUN_STARTED, now + 2, state = RunState.RUNNING))
        return runId
    }

    private fun startTool(runId: RunId, toolName: String = "write_file"): ExecutionFact =
        ExecutionFact("tool:start", RunEventType.TOOL_ITEM_STARTED, 4, turnId = TurnId("turn"),
            itemId = ItemId("${runId.value}:tool"), toolName = toolName).also { store.append(runId, it) }

    private fun finishTool(runId: RunId, start: ExecutionFact, success: Boolean?) {
        store.append(runId, start.copy(key = "tool:finish", type = RunEventType.TOOL_ITEM_COMPLETED,
            createdAt = 5, success = success, errorCode = if (success == null) "EFFECT_REVIEW_REQUIRED" else null))
    }

    private fun startWorkflow(runId: RunId): ExecutionFact =
        ExecutionFact("workflow:start", RunEventType.WORKFLOW_UPDATE_STARTED, 4,
            itemId = ItemId("${runId.value}:workflow"), toolName = "notepad_manage").also { store.append(runId, it) }

    private fun cancel(runId: RunId, now: Long = 6) {
        store.append(runId, ExecutionFact("cancelled", RunEventType.RUN_CANCELLED, now, state = RunState.CANCELLED))
    }
}
