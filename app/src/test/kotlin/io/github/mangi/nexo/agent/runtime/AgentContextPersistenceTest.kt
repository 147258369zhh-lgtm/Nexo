package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// 数据库由用例管理，避免 NexoApp 的后台预热与关闭、重开数据库竞争。
@Config(sdk = [36], application = Application::class)
class AgentContextPersistenceTest {
    private lateinit var context: Context

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After fun close() = runBlocking {
        AgentRunArchiveStore.remove(context, "context-persist")
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun committedSnapshotSurvivesDatabaseReopenAndOutboxAcknowledgement() = runBlocking {
        val request = AgentRuntimeWire.RunRequest(
            "context-persist", "", ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = ""),
            emptyList(), handoff = AgentRuntimeWire.EntryHandoff("context-persist", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"),
            operation = AgentRuntimeWire.OP_COMPACT,
        )
        val summary = ConversationMessage("assistant", "已完成前序操作。",
            contextSummary = true, compactedUserTurns = 2, summaryThroughUserTurn = 2)
        val snapshot = AgentContextSnapshot(operationId = request.runId, messages = listOf(summary),
            coveredUserTurns = 2, consumedUserTurns = 2)
        assertTrue(AgentRunCheckpointStore.start(context, request))
        AgentRunCheckpointStore.saveContext(context, request.runId, snapshot)
        val event = AgentEvent.ContextCompaction("op", "completed", 30_000, 2_000)
        AgentRunCheckpointStore.append(context, request.runId, 0, event)
        DatabaseRegistry.closeAllForTests(context)
        val checkpoint = AgentRunCheckpointStore.list(context, NexoToolDescriptors::replayVerdict).single()
        assertEquals(snapshot, checkpoint.contextSnapshot)
        assertEquals(AgentRuntimeWire.OP_COMPACT, checkpoint.operation)
        assertEquals(listOf(event), checkpoint.events)
        val result = AgentRuntimeWire.RunResult(request.runId, true, "", contextSnapshot = snapshot,
            operation = AgentRuntimeWire.OP_COMPACT)
        val completed = AgentRuntimeWire.CompletedRun(request.handoff!!, result, System.currentTimeMillis())
        assertTrue(AgentRuntimeResultStore.add(context, completed))
        AgentRunArchiveStore.add(context, AgentRunArchiveStore.ArchivedRun(completed.handoff, listOf(event), result, completed.createdAt))
        DatabaseRegistry.closeAllForTests(context)
        assertEquals(result, AgentRuntimeResultStore.list(context).single().result)
        assertEquals(result, AgentRunArchiveStore.list(context).single().result)
        AgentRuntimeResultStore.remove(context, request.runId)
        assertTrue(AgentRuntimeResultStore.list(context).isEmpty())
        assertTrue(AgentRunCheckpointStore.list(context, NexoToolDescriptors::replayVerdict).isEmpty())
        assertFalse(AgentRuntimeResultStore.add(context, completed))
    }

    @Test
    fun committedTerminalReceiptRecoversWithoutPreviousRoomWrite() = runBlocking {
        val runId = "terminal-" + java.util.UUID.randomUUID()
        val ledger = NexoExecutionStore.get(context)
        val handoff = AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "owner")
        val result = AgentRuntimeWire.RunResult(runId, false, "fixture", error = "fixture failure",
            failureCode = "FIXTURE_FAILURE", onDeviceOnly = true)
        val recorder = NexoExecutionRecorder(ledger, RunRequest(NexoRunMapper.canonicalRunId(runId),
            RunSource.CHAT, RunMode.CHAT, HostId("native-android")))
        try {
            recorder.start()
            val receipt = AgentPendingTerminalReceipt.stage(context, handoff, result)
            assertNull(AgentRuntimeResultStore.readOwned(context, runId, handoff.payload))
            assertTrue(AgentRuntimeResultStore.pendingPage(context).isEmpty())

            recorder.finish(result, cancelled = false, receiptReference = receipt.reference)
            assertNull(AgentRuntimeResultStore.readOwned(context, runId, "other owner"))
            val recovered = AgentRuntimeResultStore.readOwned(context, runId, handoff.payload)
            assertEquals(receipt.completed(), recovered)

            assertEquals(runId, AgentRuntimeResultStore.pendingPage(context).single().result.runId)
            assertNull(AgentPendingTerminalReceipt.read(context, runId))
            DatabaseRegistry.closeAllForTests(context)
            assertEquals(recovered, AgentRuntimeResultStore.readOwned(context, runId, handoff.payload))
            AgentRuntimeResultStore.remove(context, runId, handoff.source)
            assertTrue(AgentRuntimeResultStore.pendingPage(context).isEmpty())
        } finally {
            AgentPendingTerminalReceipt.discard(context, runId)
        }
    }
}
