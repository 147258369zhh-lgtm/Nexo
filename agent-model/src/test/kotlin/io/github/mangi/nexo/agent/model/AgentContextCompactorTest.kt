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
    @Test fun failedSummaryRetainsHeadAndTailDeterministically() = runBlocking {
        val compactor = AgentContextCompactor(8192, "run", runtime) {
            object : AgentContextCompactor.Summarizer {
                override fun historyInputBudget() = 4096
                override suspend fun summarize(history: List<ConversationMessage>): String =
                    throw AgentModelFailure("CONTEXT_SUMMARY_INVALID", false, "invalid")
            }
        }
        val first = compactor.compact(messages(), 0, emptySet()).toString()
        val second = compactor.compact(messages(), 0, emptySet()).toString()
        assertEquals(first, second)
        assertTrue(first.contains("[user] task"))
        assertTrue(first.contains("中间内容已省略"))
        assertTrue(first.contains("result"))
        assertTrue(first.contains("next request"))
    }

    @Test fun budgetFailureIsNotConvertedToFallback() {
        val source = messages()
        val before = source.toString()
        val compactor = AgentContextCompactor(8192, "run", runtime) {
            object : AgentContextCompactor.Summarizer {
                override fun historyInputBudget() = 4096
                override suspend fun summarize(history: List<ConversationMessage>): String =
                    throw AgentModelFailure("RUN_COST_BUDGET_EXCEEDED", false, "budget")
            }
        }
        val failure = assertThrows(AgentModelFailure::class.java) {
            runBlocking { compactor.compact(source, 0, emptySet()) }
        }
        assertEquals("RUN_COST_BUDGET_EXCEEDED", failure.code)
        assertEquals(before, source.toString())
    }

    @Test fun emptyAndUncompressedSummariesUseFallbackWithDiagnostics() = runBlocking {
        for ((reply, expected) in listOf(
            "  " to "CONTEXT_SUMMARY_EMPTY",
            "result".repeat(300) to "CONTEXT_SUMMARY_NO_REDUCTION",
        )) {
            val compactor = AgentContextCompactor(8192, "run", runtime) {
                object : AgentContextCompactor.Summarizer {
                    override fun historyInputBudget() = 4096
                    override suspend fun summarize(history: List<ConversationMessage>) = reply
                }
            }
            val result = compactor.compact(messages(), 0, emptySet())
            assertTrue(compactor.lastUsedDeterministicFallback)
            assertEquals(expected, compactor.lastFallbackDiagnostic)
            assertTrue(result.toString().contains("中间内容已省略"))
            assertTrue(result.toString().contains("next request"))
        }
    }

    @Test fun summaryPromptCapacityFailureFallsBackWithoutSuppressingItsCode() = runBlocking {
        val compactor = AgentContextCompactor(8192, "run", runtime) {
            object : AgentContextCompactor.Summarizer {
                override fun historyInputBudget() = 4096
                override suspend fun summarize(history: List<ConversationMessage>): String =
                    throw IllegalStateException("wrapped", AgentModelFailure("LOCAL_PROMPT_BUDGET", false, "capacity"))
            }
        }
        val result = compactor.compact(messages(), 0, emptySet())
        assertTrue(compactor.lastUsedDeterministicFallback)
        assertEquals("LOCAL_PROMPT_BUDGET", compactor.lastFallbackDiagnostic)
        assertTrue(result.toString().contains("next request"))
    }

    @Test fun permissionAndWrappedBudgetFailuresAreNotConvertedToFallback() {
        val failures = listOf(
            AgentModelFailure("LOCAL_NETWORK_PERMISSION_REQUIRED", false, "permission"),
            IllegalStateException("wrapped", AgentModelFailure("RUN_COST_BUDGET_EXCEEDED", false, "budget")),
            SecurityException("permission"),
        )
        failures.forEach { expected ->
            val source = messages()
            val original = source.toString()
            val compactor = AgentContextCompactor(8192, "run", runtime) {
                object : AgentContextCompactor.Summarizer {
                    override fun historyInputBudget() = 4096
                    override suspend fun summarize(history: List<ConversationMessage>): String = throw expected
                }
            }
            val actual = assertThrows(expected.javaClass) { runBlocking { compactor.compact(source, 0, emptySet()) } }
            assertSame(expected, actual)
            assertEquals(original, source.toString())
            assertFalse(compactor.lastUsedDeterministicFallback)
        }
    }

}
