package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeA2AInboundExecutorTest {
    private val request = A2AInboundExecutionRequest(
        "task", "room", "hello", emptyList(),
        access = A2AToolAccess("peer", A2AToolTier.READ_ONLY, setOf("read_file", "subagent")),
        continuationCount = 2,
        settledCalls = listOf("digest"),
    )

    private fun executor(
        state: String? = A2ATaskState.WORKING.name,
        completed: (String) -> AgentRuntimeClient.CompletedRunsQuery = { error("Unexpected outbox query") },
        run: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunResult,
    ) = AgentRuntimeA2AInboundExecutor(
        taskState = { assertEquals("task", it); state },
        runRequest = run,
        completed = completed,
        cancelRun = { error("Unexpected cancel") },
        logger = AndroidAgentLogger,
    )

    @Test fun absentOrNoLongerWorkingTasksCannotLaunch() {
        for (state in listOf(null, "CANCELED", "COMPLETED", "AUTH_REQUIRED")) {
            val executor = executor(state) { error("Unexpected submission") }
            assertThrows(A2AProtocolException::class.java) { runBlocking { executor.execute(request) } }
        }
    }

    @Test fun runtimeReceivesOnlyEffectiveToolsAndLocalContinuationFields() = runBlocking {
        val executor = executor { run ->
            assertEquals(listOf("read_file", "request_user_input"), run.toolPolicy.allowedTools)
            assertTrue("subagent" in run.toolPolicy.disallowedTools)
            assertFalse(run.config.subagentTools)
            assertTrue(run.config.apiKey.isEmpty())
            assertEquals("a2a:room", run.modelSessionId)
            assertEquals("room", run.handoff?.payload)
            assertEquals(AgentRuntimeWire.A2A_HANDOFF_SOURCE, run.handoff?.source)
            assertEquals(2, run.a2aContinuationCount)
            assertEquals(request.settledCalls, run.a2aSettledCalls)
            AgentRuntimeWire.RunResult(run.runId, true, "ok")
        }
        assertEquals("ok", executor.execute(request))
    }

    @Test fun compactReceiptMatchesTaskAndContextAndRequiresFullContent() = runBlocking {
        fun receipt(id: String, room: String, text: String, ref: String = "") = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff(id, AgentRuntimeWire.A2A_HANDOFF_SOURCE, room),
            AgentRuntimeWire.RunResult(id, true, text, contextSnapshotRef = ref), 1L,
        )
        val executor = executor(completed = { source ->
            assertEquals(AgentRuntimeWire.A2A_HANDOFF_SOURCE, source)
            AgentRuntimeClient.CompletedRunsQuery.Known(listOf(
                receipt("other", "room", "wrong task"),
                receipt("task", "other", "wrong room"),
                receipt("task", "room", "preview", "task"),
                receipt("task", "room", "complete"),
            ))
        }) { AgentRuntimeWire.RunResult(it.runId, false, "", contextSnapshotRef = it.runId) }
        assertEquals("complete", executor.execute(request))
    }
}
