package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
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
        assertEquals(1, journal.listInFlight().size)
        assertEquals("已完成整理", journal.listInFlight().single().transcript.single().content)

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
        assertTrue(journal.listInFlight().isEmpty())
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
