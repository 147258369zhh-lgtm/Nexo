package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AgentContextCompactorTest {
    private val runtime = object : AgentContextCompactor.Runtime {
        override fun checkActive() {}
        override val isOnDeviceOnly = true
        override fun origins(history: JSONArray) = emptySet<String>()
        override fun recordHistory(history: JSONArray) {}
    }

    private fun messages() = JSONArray(listOf(
        ConversationMessage("user", "task"),
        ConversationMessage("assistant", "result".repeat(200), dataOrigins = setOf("SENSITIVE_RESULT")),
        ConversationMessage("user", "next request"),
    ).map(AgentConversationCodec::toJsonObject))

    @Test fun historicalSensitivitySurvivesCompactionEvenOutsideTheActiveTurn() = runBlocking {
        val source = messages()
        val before = source.toString()
        val compactor = AgentContextCompactor(8192, "run", runtime) { sensitive ->
            assertTrue(sensitive)
            object : AgentContextCompactor.Summarizer {
                override fun historyInputBudget() = 4096
                override suspend fun summarize(history: List<ConversationMessage>) = "summary"
            }
        }
        val result = compactor.compact(source, 0, emptySet())
        assertEquals(before, source.toString())
        val summary = AgentConversationCodec.fromJsonObject(result.getJSONObject(0))
        assertTrue(summary.contextSummary)
        assertEquals(true, summary.onDeviceOnly)
        assertTrue("SENSITIVE_RESULT" in summary.dataOrigins)
        assertEquals("next request", result.getJSONObject(1).getString("content"))
    }

    @Test fun cancelledSummaryLeavesTheOriginalHistoryUntouched() {
        val source = messages()
        val before = source.toString()
        val compactor = AgentContextCompactor(8192, "run", runtime) {
            object : AgentContextCompactor.Summarizer {
                override fun historyInputBudget() = 4096
                override suspend fun summarize(history: List<ConversationMessage>): String =
                    throw CancellationException("stop")
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { compactor.compact(source, 0, emptySet()) }
        }
        assertEquals(before, source.toString())
    }
}
