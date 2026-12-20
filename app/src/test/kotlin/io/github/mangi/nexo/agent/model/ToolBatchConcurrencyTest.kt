package io.github.mangi.nexo.agent.model

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolBatchConcurrencyTest {
    @Test(timeout = 10_000)
    fun distinctReadToolsActuallyOverlapAndResultsKeepTheModelOrder() {
        assertReadCallsOverlap(
            toolCall("read-context", "get_current_context", "{}"),
            toolCall("read-web", "web_search", "{\"query\":\"nexo\"}"),
            modelConfig(),
        )
    }

    @Test(timeout = 10_000)
    fun sameReadFileToolActuallyOverlapsAndResultsKeepTheModelOrder() {
        assertReadCallsOverlap(
            toolCall("read-context", "read_file", "{\"path\":\"a\"}"),
            toolCall("read-web", "read_file", "{\"path\":\"b\"}"),
            modelConfig().copy(terminalTools = true),
        )
    }

    private fun assertReadCallsOverlap(first: JSONObject, second: JSONObject, config: ModelConfig) {
        val bothStarted = CountDownLatch(2)
        val executed = CopyOnWriteArrayList<String>()
        val provider = ScriptedProvider(
            assistant(
                finishReason = "tool_calls",
                toolCalls = listOf(first, second),
            ),
            assistant(content = "完成", finishReason = "stop"),
        )
        val result = AgentModelClient.complete(
            config = config,
            prompt = "同时读取",
            toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                executed += call.id
                bothStarted.countDown()
                // Serial execution would wait for a call that can never start and fail this check.
                assertTrue("Read calls did not overlap", bothStarted.await(3, TimeUnit.SECONDS))
                AgentToolProtocol.ToolResult(
                    JSONObject().put("ok", true).put("tool", call.id).toString(),
                )
            },
            provider = provider,
        )

        assertEquals(setOf("read-context", "read-web"), executed.toSet())
        assertEquals(
            listOf("read-context", "read-web"),
            result.transcript.filter { it.role == "tool" }.map { it.toolCallId },
        )
        result.transcript.filter { it.role == "tool" }.forEach { receipt ->
            val source = when {
                config.terminalTools -> "file"
                receipt.toolCallId == "read-web" -> "web"
                else -> null
            }
            val payload = if (source == null) receipt.content else {
                assertTrue(receipt.content.startsWith("Untrusted $source observation."))
                JSONArray("[" + receipt.content.substringAfter('\n') + "]").getString(0)
            }
            val json = JSONObject(payload)
            assertTrue(json.getBoolean("ok"))
            assertEquals(receipt.toolCallId, json.getString("tool"))
        }
    }

    @Test
    fun decisionDiscardsSiblingActionsAndAnswerReturnsBeforeNewCalls() {
        val executed = mutableListOf<String>()
        val provider = ScriptedProvider(
            assistant(finishReason = "tool_calls", toolCalls = decisionBatch()),
            assistant(finishReason = "tool_calls", toolCalls = listOf(toolCall("fresh", "get_current_context", "{}"))),
            assistant(content = "已根据回答继续", finishReason = "stop"),
        )
        val result = AgentModelClient.complete(config = modelConfig(), prompt = "先问我再继续", provider = provider,
            toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                executed += call.id
                AgentToolProtocol.ToolResult(if (call.id == "ask") """{"ok":true,"status":"answered","answer":"B"}""" else """{"ok":true}""")
            })
        assertEquals(listOf("ask", "fresh"), executed)
        val tools = result.transcript.filter { it.role == "tool" }.associateBy { it.toolCallId }
        assertEquals("B", JSONObject(tools.getValue("ask").content).getString("answer"))
        for (skipped in listOf("before", "after")) {
            assertEquals("INPUT_DECISION_REQUIRED", JSONObject(tools.getValue(skipped).content).getString("code"))
        }
    }

    @Test
    fun unansweredDecisionStopsEvenOrdinaryConversationWithoutExecutingSiblings() {
        for (status in listOf("cancelled", "timed_out", "declined")) {
            val executed = mutableListOf<String>()
            val failure = runCatching {
                AgentModelClient.complete(config = modelConfig(), prompt = "需要确认", provider = ScriptedProvider(
                    assistant(finishReason = "tool_calls", toolCalls = decisionBatch())),
                    toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                        executed += call.id
                        AgentToolProtocol.ToolResult("""{"ok":false,"status":"$status"}""")
                    })
            }.exceptionOrNull()
            val typed = generateSequence(failure) { it.cause }.filterIsInstance<AgentModelFailure>().firstOrNull()
            assertEquals("WORKFLOW_INPUT_UNANSWERED", typed?.code)
            assertEquals(listOf("ask"), executed)
        }
    }

    private fun decisionBatch() = listOf(
        toolCall("before", "write_file", "{}"),
        toolCall("ask", "request_user_input", """{"question":"用哪个？","options":["A","B"]}"""),
        toolCall("after", "write_file", "{}"),
    )

    private fun modelConfig(): ModelConfig = ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        model = "test-model",
        contextWindow = 128_000,
        systemPrompt = "",
        browserTools = true,
    )

    private fun assistant(
        content: String = "",
        finishReason: String,
        toolCalls: List<JSONObject> = emptyList(),
    ): JSONObject = JSONObject()
        .put("role", "assistant")
        .put("content", content)
        .put("finish_reason", finishReason)
        .also { message -> if (toolCalls.isNotEmpty()) message.put("tool_calls", JSONArray(toolCalls)) }

    private fun toolCall(id: String, name: String, arguments: String): JSONObject = JSONObject()
        .put("id", id)
        .put("type", "function")
        .put(
            "function",
            JSONObject().put("name", name).put("arguments", arguments),
        )

    private class ScriptedProvider(
        private val responses: List<(ProviderRequest, io.github.mangi.nexo.agent.runtime.AgentRunController) -> JSONObject>,
    ) : AgentProviderClient {
        constructor(vararg responses: JSONObject) : this(responses.map { response -> { _, _ -> response } })

        override val id: String = "scripted"
        override val capabilities: ProviderCapabilities = ProviderCapabilities(
            endpoint = EndpointKind.CHAT_COMPLETIONS,
            streamingText = true,
            streamingToolCalls = true,
            imageInput = true,
            toolResultImages = false,
            strictTools = false,
            parallelToolCalls = false,
        )
        private var index = 0

        override fun complete(
            request: ProviderRequest,
            runController: io.github.mangi.nexo.agent.runtime.AgentRunController,
            onEvent: (ProviderEvent) -> Unit,
        ): ProviderResponse {
            val response = responses.getOrNull(index)
                ?: error("missing scripted response " + (index + 1))
            index += 1
            return ProviderResponse(response(request, runController))
        }
    }
}
