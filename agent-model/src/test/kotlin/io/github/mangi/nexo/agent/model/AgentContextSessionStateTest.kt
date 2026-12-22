package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.TestPromptModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentContextSessionStateTest {
    private class Host(private val failCheckpoint: Boolean = false, private val estimateFailure: Exception? = null, private val summary: String = "已完成前两轮并保留后续目标。") : AgentContextSession.Host {
        override val budget = AgentModelContextBudgetPolicy.forCompaction(8192, 80)
        override val operationId = "run-session"
        override val embeddedProvider = false
        val snapshots = mutableListOf<AgentContextSnapshot>()
        val updates = mutableListOf<ContextCompactionUpdate>()
        override fun checkActive() {}
        override val isOnDeviceOnly = false
        override fun origins(history: JSONArray) = emptySet<String>()
        override fun recordHistory(history: JSONArray) = Unit
        override fun sensitiveToolCallIds() = emptySet<String>()
        override fun currentSystemCount() = 0
        override fun transcriptSize() = 0
        override fun publishSnapshot(snapshot: AgentContextSnapshot) {
            if (failCheckpoint) error("checkpoint failed")
            snapshots += snapshot
        }
        override fun estimateProviderInputTokens(messages: JSONArray, tools: JSONArray): Int? {
            estimateFailure?.let { throw it }
            return null
        }
        override fun emit(update: ContextCompactionUpdate) { updates += update }
        override fun createCompactor() = AgentContextCompactor(8192, operationId, this) { _ ->
            object : AgentContextCompactor.Summarizer {
                override fun historyInputBudget() = 4096
                override suspend fun summarize(history: List<ConversationMessage>) = summary
            }
        }
    }

    private fun model() = TestPromptModel(
        providerId = "provider", model = "model", systemPrompt = "system", knownContextWindow = 8192,
        autoCompactionEnabled = true,
    )

    private fun history() = JSONArray()
        .put(JSONObject().put("role", "user").put("content", "第一项请求"))
        .put(JSONObject().put("role", "assistant").put("content", "第一项已完成".repeat(300)))
        .put(JSONObject().put("role", "user").put("content", "第二项请求"))
        .put(JSONObject().put("role", "assistant").put("content", "第二项已完成".repeat(300)))
        .put(JSONObject().put("role", "user").put("content", "当前待完成请求"))

    @Test fun taskBoundaryFoldsOnlyOldResultsAndCommitsOnce() {
        val source = history()
        for (id in listOf("previous", "current")) {
            val function = JSONObject().put("name", "read_file").put("arguments", "{}")
            val call = JSONObject().put("id", id).put("type", "function").put("function", function)
            source.put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(call)))
            source.put(JSONObject().put("role", "tool").put("tool_call_id", id).put("content", id.repeat(900)))
        }
        val host = Host()
        val session = AgentContextSession(model(), source, 0, host)
        session.compactCompletedTask()
        assertTrue(source.getJSONObject(6).getString("content").contains("微压缩"))
        assertEquals("current".repeat(900), source.getJSONObject(8).getString("content"))
        assertEquals("当前待完成请求", source.getJSONObject(4).getString("content"))
        session.compactCompletedTask()
        assertEquals(1, host.snapshots.size)
        assertEquals("MICRO_COMPACTED", host.updates.last().reasonCode)
    }

    @Test fun stopDuringTokenCountDoesNotFallBackToLocalEstimation() {
        val stop = io.github.mangi.nexo.agent.runtime.AgentRunCancelledException()
        val host = Host(estimateFailure = stop)
        val session = AgentContextSession(model(), history(), 0, host)
        assertThrows(stop.javaClass) { kotlinx.coroutines.runBlocking { session.compact() } }
        assertTrue(host.snapshots.isEmpty())
        assertTrue(host.updates.isEmpty())
    }

    @Test fun checkpointPublishesBeforeReplacingMessagesAndKeepsCurrentRequest() {
        kotlinx.coroutines.runBlocking {
            val source = history()
            val host = Host()
            val session = AgentContextSession(model(), source, 0, host)
            session.compact(force = true)
            assertEquals(1, host.snapshots.size)
            assertEquals(listOf(ContextCompactionUpdate.PHASE_STARTED, ContextCompactionUpdate.PHASE_COMPLETED), host.updates.map { it.phase })
            assertTrue(source.toString().contains("当前待完成请求"))
            assertTrue(source.toString().contains("已完成前两轮"))
            assertTrue(session.snapshot() != null)
        }
    }

    @Test fun checkpointFailureKeepsOriginalMessagesAndDoesNotCommitSnapshot() {
        kotlinx.coroutines.runBlocking {
            val source = history()
            val before = source.toString()
            val host = Host(failCheckpoint = true)
            val session = AgentContextSession(model(), source, 0, host)
            try {
                session.compact(force = true)
                fail("expected checkpoint failure")
            } catch (_: IllegalStateException) {
                assertEquals(before, source.toString())
                assertNull(session.snapshot())
                assertEquals("failed", host.updates.last().phase)
            }
        }
    }
    @Test fun fallbackKeepsPublicReasonAndEmitsSpecificDiagnostic() = kotlinx.coroutines.runBlocking {
        val source = history()
        val host = Host(summary = " ")
        val session = AgentContextSession(model(), source, 0, host)
        session.compact(force = true)
        assertEquals("DETERMINISTIC_FALLBACK", host.updates.last().reasonCode)
        assertEquals("CONTEXT_SUMMARY_EMPTY", host.updates.last().diagnosticCode)
        assertTrue(source.toString().contains("当前待完成请求"))
    }

}
