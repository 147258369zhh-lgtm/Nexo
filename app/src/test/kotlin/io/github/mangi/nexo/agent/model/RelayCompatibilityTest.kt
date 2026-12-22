package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.RunModelBudgetPort
import io.github.mangi.nexo.agent.runtime.RunModelBudgetTicket
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetRecord
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelayCompatibilityTest {
    private val request = ProviderRequest(ModelConfig(
        providerId = "custom-relay", baseUrl = "https://relay.example.invalid", apiKey = "fixture",
        model = "claude-opus-5-5", systemPrompt = "",
    ), JSONArray(), JSONArray())

    private fun response(text: String = "", reason: String = "end_turn") =
        ProviderResponse(JSONObject().put("content", text).put("finish_reason", reason))

    private fun complete(
        request: ProviderRequest = this.request,
        wait: (ModelRunControl, Long) -> Unit = { _, _ -> },
        controller: AgentRunController = AgentRunController(),
        action: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): ModelRequestRetry.Result {
        val provider = object : AgentProviderClient {
            override val id = AnthropicMessagesProvider.id
            override val capabilities = AnthropicMessagesProvider.capabilities
            override fun complete(request: ProviderRequest, runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                onEvent(ProviderEvent.RequestStarted)
                onEvent(ProviderEvent.ResponseHeaders(200))
                return action(request, onEvent)
            }
        }
        return kotlinx.coroutines.runBlocking {
            AgentModelRetry(wait).complete(1, request, BudgetedAgentProvider.wrap(provider), controller, {}, { _, _ -> }, {})
        }
    }

    @Test fun emptyCompletionReplaysTheSameRequestOnceThenReturnsSuccess() {
        val attempts = mutableListOf<ProviderRequest>()
        val result = complete { current, _ ->
            attempts += current
            if (attempts.size == 1) response() else response("ok")
        }
        assertEquals(2, attempts.size)
        assertNotNull(attempts[0].onGatewayRetry)
        assertNotNull(attempts[0].onModelSwitch)
        assertNotNull(attempts[1].onGatewayRetry)
        assertNotNull(attempts[1].onModelSwitch)
        val wireRequests = attempts.map { it.copy(onGatewayRetry = null, onModelSwitch = null) }
        assertEquals(listOf(request, request.copy(isEmptyCompletionReplay = true)), wireRequests)
        assertEquals("ok", result.response.assistantMessage.getString("content"))
        assertEquals(2, result.round)
    }

    @Test fun exhaustionAndCancellationDoNotSendFurtherRequests() {
        var calls = 0
        val error = assertThrows(AgentModelFailure::class.java) {
            complete { _, _ -> calls++; response() }
        }
        assertEquals(2, calls)
        assertEquals("MODEL_EMPTY_RESPONSE", error.code)
        assertFalse(AgentModelFallbackPolicy.canTryNextOrderedModel(error))
        calls = 0
        assertThrows(AgentRunCancelledException::class.java) {
            complete(wait = { controller, _ -> controller.cancel() }) { _, _ -> calls++; response() }
        }
        assertEquals(1, calls)
    }

    @Test fun eachAttemptReservesAndSettlesItsOwnUsageBeforeTheNextSend() {
        for (allowSecond in listOf(true, false)) {
            val trace = mutableListOf<String>()
            val run = RunId("relay-test")
            val controller = AgentRunController()
            var reserves = 0
            controller.bindModelBudget(object : RunModelBudgetPort {
                override fun reserve(request: ProviderRequest, embeddedLocal: Boolean): RunModelBudgetTicket {
                    val n = ++reserves
                    trace += "reserve$n"
                    if (n == 2 && !allowSecond) throw AgentModelFailure("RUN_TOTAL_MODEL_REQUESTS_EXCEEDED", false, "budget")
                    val entry = ModelBudgetRequest("attempt-$n", run, request.config.providerId, request.config.model, "CHAT")
                    return RunModelBudgetTicket(ModelBudgetRecord(entry, run, n.toLong(), null, null), null, false)
                }

                override fun settle(ticket: RunModelBudgetTicket, usage: AgentTokenUsage?, successful: Boolean) {
                    trace += "settle${ticket.record.reservedSequence}:${usage?.inputTokens}"
                }
            })
            val send = {
                complete(controller = controller) { _, emit ->
                    trace += "send$reserves"
                    emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = reserves * 100, outputTokens = 0)))
                    if (reserves == 1) response() else response("ok")
                }
            }
            if (allowSecond) assertEquals(2, send().round)
            else assertEquals("RUN_TOTAL_MODEL_REQUESTS_EXCEEDED", assertThrows(AgentModelFailure::class.java) { send() }.code)
            val expected = listOf("reserve1", "send1", "settle1:100", "reserve2")
            assertEquals(if (allowSecond) expected + listOf("send2", "settle2:200") else expected, trace)
        }
    }

    @Test fun outputRefusalsAndUnrelatedConfigurationsAreNotReplayed() {
        var calls = 0
        val noWait: (ModelRunControl, Long) -> Unit = { _, _ -> fail("unexpected retry") }
        assertEquals(AssistantStopReason.CONTENT_FILTER, complete(wait = noWait) { _, _ ->
            calls++; response(reason = "refusal")
        }.response.stopReason)
        assertEquals(1, calls)
        for (event in listOf(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "partial"),
            ProviderEvent.HostedToolStarted("1", "search"), ProviderEvent.BlockStart(AssistantBlockKind.TOOL_CALL, 0))) {
            val failure = assertThrows(AgentModelFailure::class.java) {
                complete(wait = noWait) { _, emit -> emit(event); response() }
            }
            assertFalse(failure.retryable)
        }
        for (config in listOf(request.config.copy(model = "different"),
            request.config.copy(baseUrl = "https://api.anthropic.com"), request.config.copy(providerId = "builtin-test"))) {
            assertEquals(1, complete(request.copy(config = config), noWait) { _, _ -> response() }.round)
        }
    }

    @Test fun rateLimitWaitsForTheServerAndStopsForExcessiveDelay() {
        var calls = 0
        val delays = mutableListOf<Long>()
        val result = complete(wait = { _, delay -> delays += delay }) { _, _ ->
            if (++calls == 1) throw AgentModelFailure.http(429, "{}", retryAfter = "17")
            response("ok")
        }
        assertEquals(2, result.round)
        assertEquals(listOf(17_000L), delays)
        calls = 0
        val failure = assertThrows(AgentModelFailure::class.java) {
            complete(wait = { _, _ -> fail("excessive delay") }) { _, _ ->
                calls++
                throw AgentModelFailure.http(429, "{}", retryAfter = "61")
            }
        }
        assertEquals(1, calls)
        assertEquals("HTTP_429", failure.code)
        assertFalse(AgentModelFallbackPolicy.canTryNextOrderedModel(failure))
    }

    @Test fun responsesPreservesTerminalAndStreamOnlyRefusals() {
        fun parse(vararg events: String) = ProviderResponse(OpenAiResponsesProvider.readStreamingResponse(
            events.joinToString("") { "data: $it\n\n" }.byteInputStream(), AgentRunController(), {},
        ))
        val nested = parse("""{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":""}]}]}}""")
        assertEquals(AssistantStopReason.CONTENT_FILTER, nested.stopReason)
        assertFalse(RelayEmptyCompletion.isEmpty(nested))
        val streamOnly = parse("""{"type":"response.refusal.delta","delta":""}""",
            """{"type":"response.completed","response":{"status":"completed","output":[]}}""")
        assertEquals(AssistantStopReason.CONTENT_FILTER, streamOnly.stopReason)
        val aborted = assertThrows(AgentModelFailure::class.java) {
            parse("""{"type":"response.refusal.delta","delta":""}""")
        }
        assertEquals("MODEL_CONTENT_FILTER", aborted.code)
        assertFalse(AgentModelFallbackPolicy.canTryNextOrderedModel(aborted))
        val normal = parse("""{"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":""}]}]}}""")
        assertTrue(RelayEmptyCompletion.isEmpty(normal))
        val opaque = parse("""{"type":"response.completed","response":{"status":"completed","output":[{"type":"reasoning","encrypted_content":"fixture"}]}}""")
        assertFalse(RelayEmptyCompletion.isEmpty(opaque))
        val malformed = parse("""{"type":"response.completed","response":{"status":"completed","output":{"type":"unknown"}}}""")
        assertFalse(RelayEmptyCompletion.isEmpty(malformed))
        val missingStatus = parse("""{"type":"response.completed","response":{"output":[]}}""")
        assertFalse(RelayEmptyCompletion.isEmpty(missingStatus))
        val missingToolHeader = parse("""{"type":"response.function_call_arguments.delta","item_id":"1","delta":"{}"}""",
            """{"type":"response.completed","response":{"status":"completed","output":[]}}""")
        assertFalse(RelayEmptyCompletion.isEmpty(missingToolHeader))
    }
}
