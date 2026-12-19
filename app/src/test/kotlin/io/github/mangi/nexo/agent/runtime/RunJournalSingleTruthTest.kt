package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.app.Application
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.repository.ApprovalCancellation
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RunJournalSingleTruthTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun singleTruthWritesOnlyToNexoRunDbWithZeroShadowJsonlFiles() = runBlocking {
        val journal = RunJournal.get(context)
        val request = AgentRuntimeWire.RunRequest(
            runId = "single-truth-run-1",
            prompt = "整理今日笔记",
            config = ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
            ),
            images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "single-truth-run-1",
                source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                payload = AgentUiHandoffPayload(conversationId = "conv-1").toJson(),
            ),
        )

        assertTrue(journal.startInFlight(request))
        journal.appendInFlightEvent(request.runId, 0, AgentEvent.RunStarted(0, 0, 2, false))
        journal.saveInFlightTranscript(
            request.runId,
            listOf(ConversationMessage(role = "assistant", content = "已完成整理")),
        )
        assertEquals(1, journal.listInFlight(NexoToolDescriptors::replayVerdict).size)
        assertEquals("已完成整理", journal.listInFlight(NexoToolDescriptors::replayVerdict).single().transcript.single().content)

        val completed = AgentRuntimeWire.CompletedRun(
            handoff = request.handoff!!,
            result = AgentRuntimeWire.RunResult(request.runId, true, "已完成整理"),
            createdAt = 1_700_000_000_000L,
        )
        assertTrue(journal.addTerminalResult(completed))
        assertEquals(1, journal.listTerminalResults().size)
        assertEquals("已完成整理", journal.readOwnedResult(request.runId, request.handoff!!.payload)?.result?.content)

        val shadowFiles = listOf(context.filesDir, context.noBackupFilesDir, context.cacheDir)
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.name.endsWith(".jsonl") }.toList() }
        assertTrue("Expected zero shadow .jsonl files, found: $shadowFiles", shadowFiles.isEmpty())

        journal.acknowledgeResult(request.runId)
        assertTrue(journal.listTerminalResults().isEmpty())
        assertTrue(journal.listInFlight(NexoToolDescriptors::replayVerdict).isEmpty())
    }

    @Test
    fun waitingForApprovalSurvivesCrashRecoveryAndTransitionsCleanly() = runBlocking {
        val store = NexoExecutionStore.get(context)
        val runId = RunId("run-approval-suspend-1")
        val canonicalRequest = RunRequest(
            runId = runId,
            source = RunSource.CHAT,
            mode = RunMode.CHAT,
            hostId = HostId("native-android"),
            sessionId = SessionId("session-1"),
        )
        store.create(canonicalRequest, now = 1_000L)
        store.append(runId, ExecutionFact("run:admitted", RunEventType.RUN_ADMITTED, 1_001L, state = RunState.ADMITTED))
        store.append(runId, ExecutionFact("run:started", RunEventType.RUN_STARTED, 1_002L, state = RunState.RUNNING))

        val journal = RunJournal.get(context)
        val pending = PendingApprovalRequest(
            approvalId = "apr-1",
            runId = runId,
            toolName = "shell_exec",
            origin = "LOCAL_USER",
            riskClass = "HIGH",
            summaryJson = """{"title":"执行命令"}""",
            createdAtMs = 1_003L,
            expiresAtMs = 1_003L + 86_400_000L,
        )
        val checkpointJson = """{"format":"nexo-runtime-checkpoint","schema_version":1,"transcript":[{"role":"user","content":"run script"}]}"""
        journal.commitApprovalSuspended(runId, pending, checkpointPayload = checkpointJson, nowMs = 1_003L)

        // Simulate runtime process restart and abandoned-run reconciliation with 0 live roots.
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()

        val reloadedJournal = RunJournal.get(context)
        reloadedJournal.reconcileAbandonedRuns(liveRoots = emptySet(), nowMs = 2_000L)

        val waiting = reloadedJournal.listWaitingForApproval()
        assertEquals(1, waiting.size)
        assertEquals(RunState.WAITING_FOR_APPROVAL, waiting.single().state)
        assertEquals(checkpointJson, reloadedJournal.loadCheckpoint(runId)?.payload)

        // Diagnostics must report single truth authority without shadow divergence.
        val diag = NexoExecutionDiagnostics.report(NexoExecutionStore.get(context), emptyList())
        assertEquals(NexoExecutionDiagnostics.RECOVERY_AUTHORITY, diag.getString("recoveryAuthority"))
        assertTrue(diag.getBoolean("recoveryEnabled"))
        assertTrue(diag.getInt("verifiedCheckpoints") >= 1)

        assertEquals(null, reloadedJournal.commitApprovalDecision(
            runId, "another-id", pending.toolName, true, ApprovalGrantScope.ONCE, nowMs = 2_500L,
        ))
        assertEquals(RunState.WAITING_FOR_APPROVAL, reloadedJournal.findRun(runId)?.state)
        // Approve transitions WAITING_FOR_APPROVAL -> RUNNING cleanly.
        reloadedJournal.commitApprovalDecision(
            runId = runId,
            approvalId = pending.approvalId,
            toolName = pending.toolName,
            approved = true,
            scope = ApprovalGrantScope.ONCE,
            nowMs = 2_500L,
        )
        assertEquals(RunState.RUNNING, reloadedJournal.findRun(runId)?.state)
        assertTrue(reloadedJournal.listWaitingForApproval().isEmpty())
        assertEquals(null, reloadedJournal.commitApprovalDecision(
            runId, pending.approvalId, pending.toolName, true, ApprovalGrantScope.ONCE, nowMs = 2_501L,
        ))
    }

    private fun running(id: String): RunId {
        val run = RunId(id)
        val store = NexoExecutionStore.get(context)
        store.create(RunRequest(run, source = RunSource.CHAT, mode = RunMode.CHAT,
            hostId = HostId("native-android"), sessionId = SessionId("shared-session")), 1_000)
        store.append(run, ExecutionFact("run:admitted", RunEventType.RUN_ADMITTED, 1_001, state = RunState.ADMITTED))
        store.append(run, ExecutionFact("run:started", RunEventType.RUN_STARTED, 1_002, state = RunState.RUNNING))
        return run
    }

    private fun ticket(owner: RunId) = PendingApprovalRequest(
        approvalId = "ticket-${owner.value}", runId = owner, toolName = "terminal",
        origin = "local_chat", riskClass = "WRITE", summaryJson = "{}",
        createdAtMs = 1_003, expiresAtMs = 50_000,
    )

    private suspend fun chain(name: String, legacy: Boolean = false): List<RunId> {
        val journal = RunJournal.get(context)
        val store = NexoExecutionStore.get(context)
        val ids = (1..3).map { RunId("$name-$it") }
        for ((index, owner) in ids.withIndex()) {
            running(owner.value)
            val pending = ticket(owner)
            journal.commitApprovalSuspended(owner, pending, nowMs = 1_003L + index * 10)
            // The host can replay the root mirror after the active recorder has already committed.
            journal.commitApprovalSuspended(ids.first(), pending, nowMs = 1_004L + index * 10)
            if (index < ids.lastIndex) {
                assertNotNull(journal.commitApprovalDecision(
                    owner, pending.approvalId, pending.toolName, true,
                    if (index == 0) ApprovalGrantScope.ONCE else ApprovalGrantScope.FOR_THIS_RUN,
                    nowMs = 1_005L + index * 10, resumedRunId = ids[index + 1].value,
                ))
            }
        }
        if (legacy) {
            // Reproduce the pre-upgrade ledger layout in this isolated test database. Only the
            // original and the active continuation carried the third suspension at that time.
            val middle = ids[1]
            val db = store.writableDatabase
            val last = checkNotNull(store.find(middle)).lastSequence
            assertEquals("approval:suspended:${ticket(ids.last()).approvalId}", store.timeline(middle).last().fact.key)
            db.execSQL("DELETE FROM execution_events WHERE run_id=? AND sequence=?", arrayOf<Any>(middle.value, last))
            db.execSQL("UPDATE execution_runs SET state='RUNNING',last_sequence=? WHERE run_id=?",
                arrayOf<Any>(last - 1, middle.value))
        }
        return ids
    }

    @Test fun thirdRejectionClosesEveryOwnerOnceAndOldTicketsCannotSettleTheNewWait() = runBlocking {
        val owners = chain("reject")
        val unrelated = running("same-session")
        val journal = RunJournal.get(context)
        val current = ticket(owners.last())
        val old = ticket(owners[1])
        assertEquals(null, journal.commitApprovalDecision(
            owners[1], old.approvalId, old.toolName, false, ApprovalGrantScope.ONCE, nowMs = 1_040,
        ))
        assertEquals(null, journal.commitApprovalDecision(
            owners[1], old.approvalId, old.toolName, true, ApprovalGrantScope.ONCE,
            nowMs = 1_041, resumedRunId = "late-child",
        ))
        journal.commitApprovalSuspended(owners[1], old, nowMs = 1_042)
        for (owner in owners) {
            assertEquals(RunState.WAITING_FOR_APPROVAL, journal.findRun(owner)?.state)
            val key = "approval:suspended:${current.approvalId}"
            val facts = journal.timeline(owner).map { it.fact }
            assertEquals(key, facts.last().key)
            assertEquals(NexoExecutionIds.item(owner, key), facts.single { it.key == key }.itemId?.value)
        }
        assertNotNull(journal.commitApprovalDecision(
            owners.last(), current.approvalId, current.toolName, false, ApprovalGrantScope.ONCE, nowMs = 1_043,
        ))
        assertEquals(null, journal.commitApprovalDecision(
            owners.first(), current.approvalId, current.toolName, true, ApprovalGrantScope.ONCE,
            nowMs = 1_044, resumedRunId = "replayed",
        ))
        for (owner in owners) {
            assertEquals(RunState.FAILED, journal.findRun(owner)?.state)
            assertEquals(1, journal.timeline(owner).count { it.fact.key == "approval:reject:${current.approvalId}" })
        }
        assertEquals(RunState.RUNNING, journal.findRun(unrelated)?.state)
    }

    @Test fun thirdCancellationFromRootClosesAllOwnersAfterRestart() = runBlocking {
        val owners = chain("cancel")
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        val store = NexoExecutionStore.get(context)
        val cancelled = store.cancelApprovalWait(owners.first(), 1_040)
        assertEquals(ApprovalCancellation.Cancelled(owners.toSet()), cancelled)
        for (owner in owners) assertEquals(RunState.CANCELLED, store.find(owner)?.state)
        val current = ticket(owners.last())
        assertEquals(null, RunJournal.get(context).commitApprovalDecision(
            owners.last(), current.approvalId, current.toolName, true,
            ApprovalGrantScope.ONCE, nowMs = 1_041, resumedRunId = "late",
        ))
    }

    @Test fun upgradedThirdWaitClosesMissingIntermediateMirrorsForRejectionAndCancellation() = runBlocking {
        val denied = chain("legacy-reject", legacy = true)
        val cancelled = chain("legacy-cancel", legacy = true)
        RunJournal.resetForTests()
        NexoExecutionStore.closeForTests()
        val store = NexoExecutionStore.get(context)
        val current = ticket(denied.last())
        assertNotNull(RunJournal.get(context).commitApprovalDecision(
            denied.last(), current.approvalId, current.toolName, false, ApprovalGrantScope.ONCE, nowMs = 1_040,
        ))
        for (owner in denied) assertEquals(RunState.FAILED, store.find(owner)?.state)
        assertEquals(ApprovalCancellation.Cancelled(cancelled.toSet()), store.cancelApprovalWait(cancelled.first(), 1_041))
        for (owner in cancelled) assertEquals(RunState.CANCELLED, store.find(owner)?.state)
    }

    @Test fun upgradedApprovalRebindsEveryPredecessorAndRejectsStaleCompletion() = runBlocking {
        val owners = chain("legacy-allow", legacy = true)
        val current = ticket(owners.last())
        val journal = RunJournal.get(context)
        assertEquals(null, journal.commitLinkedTerminal(owners[1], RunState.FAILED, owners.last().value))
        assertNotNull(journal.commitApprovalDecision(
            owners.last(), current.approvalId, current.toolName, true, ApprovalGrantScope.ONCE,
            nowMs = 1_040, resumedRunId = "newest",
        ))
        for (old in owners.drop(1)) {
            assertEquals(null, journal.commitLinkedTerminal(owners.first(), RunState.FAILED, old.value))
        }
        journal.commitApprovalSuspended(owners.last(), current, nowMs = 1_041)
        for (owner in owners) assertEquals(RunState.RUNNING, journal.findRun(owner)?.state)
        assertNotNull(journal.commitLinkedTerminal(owners.first(), RunState.SUCCEEDED, "newest"))
        for (owner in owners) assertEquals(RunState.SUCCEEDED, journal.findRun(owner)?.state)
    }

    @Test fun fabricatedResumeEventCannotAttachAnUnrelatedRunningOwner() = runBlocking {
        val store = NexoExecutionStore.get(context)
        val unrelated = running("other-owner")
        val owner = running("real-owner")
        val forged = ExecutionFact(
            key = "approval:resume:forged", type = RunEventType.RUN_RESUMED, createdAt = 1_003,
            state = RunState.RUNNING, success = true, toolName = "terminal",
            payloadRef = "nexo-approval://forged:once/${owner.value}",
        )
        assertTrue(runCatching { store.append(unrelated, forged) }.isFailure)
        RunJournal.get(context).commitApprovalSuspended(owner, ticket(owner), nowMs = 1_004)
        assertEquals(ApprovalCancellation.Cancelled(setOf(owner)), store.cancelApprovalWait(owner, 1_005))
        assertEquals(RunState.RUNNING, store.find(unrelated)?.state)
    }


    @Test fun cancellationAndDecisionRaceHaveOnlyOneWinner() = runBlocking {
        val store = NexoExecutionStore.get(context)
        val journal = RunJournal.get(context)
        repeat(5) { index ->
            val run = RunId("run-race-$index")
            store.create(RunRequest(run, source = RunSource.CHAT, mode = RunMode.CHAT,
                hostId = HostId("native-android"), sessionId = SessionId("session")), 1_000)
            store.append(run, ExecutionFact("run:admitted", RunEventType.RUN_ADMITTED, 1_001, state = RunState.ADMITTED))
            val ticket = PendingApprovalRequest(
                approvalId = "race-$index", runId = run, toolName = "terminal", origin = "local_chat",
                riskClass = "WRITE", summaryJson = "{}", createdAtMs = 1_002, expiresAtMs = 50_000,
            )
            journal.commitApprovalSuspended(run, ticket, nowMs = 1_002)
            val go = kotlinx.coroutines.CompletableDeferred<Unit>()
            val cancel = async(kotlinx.coroutines.Dispatchers.IO) {
                go.await()
                store.cancelApprovalWait(run, 1_003) is io.github.mangi.nexo.data.repository.ApprovalCancellation.Cancelled
            }
            val decision = async(kotlinx.coroutines.Dispatchers.IO) {
                go.await()
                journal.commitApprovalDecision(run, ticket.approvalId, ticket.toolName, true, ApprovalGrantScope.ONCE,
                    nowMs = 1_003, resumedRunId = "child-$index") != null
            }
            go.complete(Unit)
            assertTrue(cancel.await() xor decision.await())
            assertEquals(if (cancel.await()) RunState.CANCELLED else RunState.RUNNING, store.find(run)?.state)
            if (decision.await()) {
                assertEquals(null, journal.commitLinkedTerminal(run, RunState.FAILED, "wrong-child"))
                assertNotNull(journal.commitLinkedTerminal(run, RunState.SUCCEEDED, "child-$index"))
            }
        }
    }

    @Test
    fun rejectedApprovalTransitionsWaitingRunToFailed() = runBlocking {
        val store = NexoExecutionStore.get(context)
        val runId = RunId("run-approval-reject-1")
        val canonicalRequest = RunRequest(
            runId = runId,
            source = RunSource.CHAT,
            mode = RunMode.CHAT,
            hostId = HostId("native-android"),
            sessionId = SessionId("session-2"),
        )
        store.create(canonicalRequest, now = 1_000L)
        store.append(runId, ExecutionFact("run:admitted", RunEventType.RUN_ADMITTED, 1_001L, state = RunState.ADMITTED))
        store.append(runId, ExecutionFact("run:started", RunEventType.RUN_STARTED, 1_002L, state = RunState.RUNNING))

        val journal = RunJournal.get(context)
        val pending = PendingApprovalRequest(
            approvalId = "apr-reject-1",
            runId = runId,
            toolName = "file_delete",
            origin = "LOCAL_USER",
            riskClass = "HIGH",
            summaryJson = """{"title":"删除文件"}""",
            createdAtMs = 1_003L,
            expiresAtMs = 1_003L + 86_400_000L,
        )
        journal.commitApprovalSuspended(runId, pending, nowMs = 1_003L)
        journal.commitApprovalDecision(
            runId = runId,
            approvalId = pending.approvalId,
            toolName = pending.toolName,
            approved = false,
            scope = ApprovalGrantScope.ONCE,
            reason = "USER_REJECTED",
            nowMs = 2_000L,
        )
        val finalRun = journal.findRun(runId)
        assertNotNull(finalRun)
        assertEquals(RunState.FAILED, finalRun?.state)
    }
}
