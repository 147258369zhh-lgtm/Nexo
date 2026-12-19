package io.github.mangi.nexo.agent.model

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentContextSummarizerTest {
    private val budget = AgentModelContextBudgetPolicy.forCompaction(8192, 80)
    private val history = listOf(ConversationMessage("user", "task", sourcePluginIds = setOf("origin-id")))
    private val finishes = mutableListOf<Boolean>()
    private var attempts = 0
    private var finishFailure: Exception? = null

    private fun summarizer(reply: ((ProviderEvent) -> Unit) -> ProviderResponse) =
        AgentContextSummarizer(budget, 8192, 8192, false, "", {}) {
            object : AgentContextSummarizer.Request {
                override suspend fun complete(
                    messages: JSONArray,
                    outputLimit: Int,
                    attempt: Int,
                    maxAttempts: Int,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse {
                    assertEquals(++attempts, attempt)
                    assertEquals(2, maxAttempts)
                    assertEquals(budget.outputReserveTokens, outputLimit)
                    assertFalse(messages.toString().contains("origin-id"))
                    return reply(onEvent)
                }
                override fun finish(success: Boolean) {
                    finishes += success
                    finishFailure?.let { throw it }
                }
            }
        }

    @Test fun failedSettlementCannotRetryTheRequestOrSettleItTwice() {
        finishFailure = IOException("metrics unavailable")
        assertThrows(IOException::class.java) {
            runBlocking {
                summarizer {
                    ProviderResponse(JSONObject().put("content", "Completed.").put("finish_reason", "stop"))
                }.summarize(history)
            }
        }
        assertEquals(1, attempts)
        assertEquals(listOf(true), finishes)
    }

    @Test fun transportStopIsNeverRetriedAsAnIoFailure() {
        class Stop : IOException(), io.github.zhh_lgtm.nexo.run.RunStopSignal
        assertThrows(Stop::class.java) { runBlocking { summarizer { throw Stop() }.summarize(history) } }
        assertEquals(1, attempts)
        assertEquals(listOf(false), finishes)
    }

    @Test fun transientReadFailureRetriesOnceAndTrimsUnfinishedTail() = runBlocking {
        val text = "一段完整的摘要。".repeat(50)
        val result = summarizer {
            if (attempts == 1) throw IOException("interrupted stream")
            ProviderResponse(JSONObject().put("content", text + "未完成").put("finish_reason", "length"))
        }.summarize(history)
        assertEquals(text, result)
        assertEquals(2, attempts)
        assertEquals(listOf(true), finishes)
    }

    @Test fun toolAttemptCannotProduceASummary() {
        val failure = assertThrows(AgentModelFailure::class.java) {
            runBlocking {
                summarizer { emit ->
                    emit(ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, 0))
                    error("must stop before tool arguments")
                }.summarize(history)
            }
        }
        assertEquals("CONTEXT_SUMMARY_INVALID", failure.code)
        assertEquals(1, attempts)
        assertEquals(listOf(false), finishes)
    }

    @Test fun cancellationIsTerminalAndSettlesOnce() {
        assertThrows(CancellationException::class.java) {
            runBlocking { summarizer { throw CancellationException("stop") }.summarize(history) }
        }
        assertEquals(1, attempts)
        assertEquals(listOf(false), finishes)
    }
}
