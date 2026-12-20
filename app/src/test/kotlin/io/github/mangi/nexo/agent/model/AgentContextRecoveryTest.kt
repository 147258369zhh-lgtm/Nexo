package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentContextRecoveryTest {
    private val config = ModelConfig(
        baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "固定约束",
        contextWindow = 900_000,
    )

    @Test
    fun unknownWindowUsesConservativeFallbackBudgetAndStillRuns() {
        val threshold = ContextBudgetPolicy.forCompaction(null).triggerInputTokens
        for (window in listOf(null, 0, -1)) for (input in listOf(threshold - 1, threshold)) {
            var summaries = 0
            val result = AgentModelClient.complete(config.copy(contextWindow = window, supportsTools = false), "继续",
                AgentToolProtocol.ToolExecutor { error("不应执行工具") },
                history = history(), provider = provider { request, emit ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        summaries++
                        response("摘要")
                    } else {
                        assertNull("Compaction's fallback reserve must not cap the chat reply", request.contextOutputTokenCeiling)
                        assertFalse(ProviderBudgetOutputLimit.apply(JSONObject().put("model", config.model), request,
                            EndpointKind.CHAT_COMPLETIONS).has("max_tokens"))
                        emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = input)))
                        response("完成")
                    }
                })
            assertEquals("完成", result.content)
            assertEquals("未知窗口应在达到回退阈值时触发一次压缩", if (input == threshold) 1 else 0, summaries)
        }
    }

    @Test
    fun automaticCompactionUsesOnlyActualInputUsageAndConfiguredWindow() {
        for (input in listOf(null, 300_000, 629_999, 630_000)) {
            var summaries = 0
            val events = mutableListOf<AgentEvent>()
            val result = AgentModelClient.complete(config, "继续",
                AgentToolProtocol.ToolExecutor { error("不应执行工具") },
                history = history(), onEvent = events::add, provider = provider { request, emit ->
                    if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                        summaries++
                        response("此前任务已完成。")
                    } else {
                        assertTrue(request.messages.toString().contains("长".repeat(100)))
                        emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = input, outputTokens = 800_000)))
                        response("完成")
                    }
                })
            if (input == 630_000) assertTrue(summaries >= 1) else assertEquals(0, summaries)
            assertEquals("完成", result.content)
            val completed = events.filterIsInstance<AgentEvent.ContextCompaction>().lastOrNull()
            if (input == 630_000) {
                assertEquals(630_000, completed!!.tokensBefore)
                assertNull(completed.tokensAfter)
            } else assertNull(completed)
        }
    }

    @Test
    fun disabledAutomaticCompactionStillAllowsManualCompaction() {
        val disabled = config.copy(autoCompactionEnabled = false)
        var summaries = 0
        val events = mutableListOf<AgentEvent>()
        val provider = provider { request, emit ->
            if (request.purpose == ProviderRequestPurpose.COMPACTION) {
                summaries++
                response("此前任务已完成。")
            } else {
                emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 850_000)))
                response("完成")
            }
        }
        val answer = AgentModelClient.complete(disabled, "继续", AgentToolProtocol.ToolExecutor { error("不应执行工具") },
            history = history(), provider = provider, onEvent = events::add)
        assertEquals("完成", answer.content)
        assertEquals(0, summaries)
        assertTrue(events.none { it is AgentEvent.ContextCompaction })
        assertNull(answer.contextSnapshot)

        val manual = AgentModelClient.complete(disabled, "", AgentToolProtocol.ToolExecutor { error("不应执行工具") },
            history = history(), provider = provider, compactOnly = true)
        assertEquals(1, summaries)
        assertNotNull(manual.contextSnapshot)
        assertTrue(manual.transcript.isEmpty())
    }

    @Test
    fun compactionDoesNotRepeatUntilNewUsageArrives() = runBlocking {
        val messages = messages()
        var summaries = 0
        val session = createAgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            summaries++
            response("历史已完成。")
        }, AgentRunController(), { emptySet() }, {}, {})
        session.observeInputTokens(630_000)
        session.compact()
        session.compact()
        assertEquals(1, summaries)
        assertNotNull(session.snapshot())
    }

    @Test
    fun summaryFailuresRetryOnlyTransientErrorsAndCommitFallback() {
        for ((code, retryable) in listOf("CONTEXT_OVERFLOW" to false, "MODEL_TIMEOUT" to true)) {
            val messages = messages()
            var requests = 0
            val session = createAgentContextSession(config, messages, 1, "operation", provider { request, _ ->
                assertEquals(ProviderRequestPurpose.COMPACTION, request.purpose)
                requests++
                throw AgentModelFailure(code, retryable, "fixture")
            }, AgentRunController(), { emptySet() }, {}, {})
            runBlocking { session.compact(force = true) }
            assertEquals(if (retryable) 2 else 1, requests)
            assertNotNull(session.snapshot())
            assertTrue(messages.toString().contains("中间内容已省略"))
        }
    }

    @Test
    fun missingCompactionConfigUsesFallbackWithoutCallingProvider() {
        val messages = messages()
        var requests = 0
        val fixture = provider { _, _ -> requests++; response("unexpected") }
        val session = createAgentContextSession(config, messages, 1, "operation", fixture,
            AgentRunController(), { emptySet() }, {}, {}, compactionConfig = null)
        runBlocking { session.compact(force = true) }
        assertEquals(0, requests)
        assertNotNull(session.snapshot())
        assertTrue(messages.toString().contains("中间内容已省略"))
    }

    @Test
    fun oversizeSummaryIsOnlyTrimmedAtACompleteBoundary() {
        val limit = AgentContextSummarizer.summaryCharLimit(config.contextWindow)
        val complete = "结".repeat(limit - 8) + "。"
        assertEquals(complete, AgentContextSummarizer.trimToSummaryLimit(complete + "未完".repeat(20), limit))
        assertNull(AgentContextSummarizer.trimToSummaryLimit("长".repeat(limit - 1) + "🚲", limit))
    }

    @Test
    fun invalidSummaryDoesNotRetryAndCommitsFallback() {
        for ((content, stop) in listOf("" to "stop", "半截" to "length", "长".repeat(12_001) to "stop")) {
            val messages = messages()
            var requests = 0
            val session = createAgentContextSession(config, messages, 1, "operation", provider { _, _ ->
                requests++
                response(content, stop)
            }, AgentRunController(), { emptySet() }, {}, {})
            runBlocking { session.compact(force = true) }
            assertEquals(1, requests)
            assertNotNull(session.snapshot())
            assertTrue(messages.toString().contains("中间内容已省略"))
        }
    }

    @Test
    fun emptyLengthResponseIsNotReplayedEvenWhenInputIsNearWindow() {
        var requests = 0
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(config, "继续", AgentToolProtocol.ToolExecutor { error("不应执行工具") },
                history = history(), provider = provider { _, emit ->
                    requests++
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 850_000)))
                    response("", "length")
                })
        }
        assertEquals("MODEL_OUTPUT_LIMIT", (failure.cause as AgentModelFailure).code)
        assertEquals(1, requests)
        assertTrue(failure.transcript.isEmpty())
    }

    @Test
    fun truncatedResponseNeverExecutesToolCalls() {
        val failure = assertThrows(AgentModelExecutionException::class.java) {
            AgentModelClient.complete(config, "继续", AgentToolProtocol.ToolExecutor { error("不应执行工具") },
                provider = provider { _, _ -> ProviderResponse(response("partial", "length").assistantMessage.put(
                    "tool_calls", JSONArray().put(JSONObject().put("id", "cut").put("type", "function")
                        .put("function", JSONObject().put("name", "fixture").put("arguments", "{}"))))) })
        }
        assertEquals("MODEL_OUTPUT_LIMIT", (failure.cause as AgentModelFailure).code)
        assertTrue(failure.transcript.isEmpty())
    }

    @Test
    fun failedChatAttemptUsageCannotTriggerCompactionAfterRetry() = runBlocking {
        var requests = 0
        val loop = AgentLoop(
            config, messages(), JSONArray(), provider { request, emit ->
                assertEquals(ProviderRequestPurpose.CHAT, request.purpose)
                if (++requests == 1) {
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 850_000)))
                    throw AgentModelFailure.incompleteStream("fixture")
                }
                response("完成")
            }, AgentToolProtocol.ToolExecutor { error("不应执行工具") }, AgentRunController(), AgentTraceFormatter(), {},
            modelRetry = AgentModelRetry { _, _ -> }, systemCount = 1,
        )
        assertEquals("完成", loop.run().content)
        assertEquals(2, requests)
        assertNull(loop.contextSnapshot())
    }

    @Test
    fun summaryCancellationKeepsOriginalContext() {
        val messages = messages()
        val original = messages.toString()
        val controller = AgentRunController()
        val session = createAgentContextSession(config, messages, 1, "operation", provider { _, _ ->
            controller.cancel()
            response("不应提交")
        }, controller, { emptySet() }, {}, { fail("取消时不能提交") })
        assertThrows(Exception::class.java) { runBlocking { session.compact(force = true) } }
        assertEquals(original, messages.toString())
        assertNull(session.snapshot())
    }

    @Test
    fun summariesHaveAShorterDeadlineThanStreamingChat() {
        val summary = AgentHttpClient.modelClient(ProviderRequestPurpose.COMPACTION)
        val chat = AgentHttpClient.modelClient(ProviderRequestPurpose.CHAT)
        assertTrue(summary.readTimeoutMillis > 0)
        assertEquals(summary.readTimeoutMillis, summary.callTimeoutMillis)
        assertEquals(summary.readTimeoutMillis, chat.readTimeoutMillis)
        assertEquals(maxOf(chat.readTimeoutMillis * 3, 360_000), chat.callTimeoutMillis)
    }

    private fun history() = listOf(
        ConversationMessage("user", "旧任务"),
        // Supply an older completed pair and a short protected tail. Actual usage is supplied
        // separately so the fixture does not itself exceed the unknown-window fallback.
        ConversationMessage("assistant", "长".repeat(1_400)),
        ConversationMessage("user", "保留的请求"),
        ConversationMessage("assistant", "保留的回答"),
    )

    private fun messages() = JSONArray().put(JSONObject().put("role", "system").put("content", "固定约束")).also { source ->
        history().forEach { source.put(AgentConversationCodec.toJsonObject(it)) }
    }

    private fun response(text: String, stop: String = "stop") = ProviderResponse(
        JSONObject().put("role", "assistant").put("content", text).put("finish_reason", stop),
    )

    private fun provider(block: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse) = object : AgentProviderClient {
        override val id = "fixture"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, true, true, false, false)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse =
            block(request, onEvent)
    }
}
