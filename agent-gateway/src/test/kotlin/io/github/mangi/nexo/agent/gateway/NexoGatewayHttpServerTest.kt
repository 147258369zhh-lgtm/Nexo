package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.agent.gateway.allin.AllInProtocol
import io.github.mangi.nexo.agent.model.AssistantBlockKind
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoGatewayHttpServerTest {
    @Test fun countTokensUsesLocalEstimateAndDoesNotCallProvider() {
        var calls = 0
        withServer(listOf(route()), complete = { _, _, _ -> calls++; response("unexpected") }) { _, port ->
            val body = """{"model":"provider/model","system":"instructions","messages":[{"role":"user","content":"hello"}],"tools":[{"name":"lookup","input_schema":{"type":"object"}}]}"""
            val result = post(port, "/v1/messages/count_tokens", body)
            assertTrue(result, result.startsWith("HTTP/1.1 200 OK"))
            assertTrue(JSONObject(result.substringAfter("\r\n\r\n")).getInt("input_tokens") > 0)
            assertEquals(0, calls)
            val denied = request(port, "POST /v1/messages/count_tokens HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n\r\n$body")
            assertTrue(denied, denied.startsWith("HTTP/1.1 401 Unauthorized"))
        }
    }

    @Test fun silentStreamsSendKeepaliveBeforeCompletion() {
        withServer(listOf(route()), heartbeatIntervalMs = 40, complete = { _, _, _ ->
            Thread.sleep(180)
            response("hello")
        }) { _, port ->
            for (path in listOf("/v1/chat/completions", "/v1/responses", "/v1/messages")) {
                val body = if (path == "/v1/responses") """{"model":"provider/model","stream":true,"input":"hi"}"""
                else """{"model":"provider/model","max_tokens":32,"stream":true,"messages":[{"role":"user","content":"hi"}]}"""
                val result = post(port, path, body)
                assertTrue(result, result.contains(": keepalive\n\n"))
                assertTrue(result, result.endsWith("0\r\n\r\n"))
            }
        }
    }
    @Test fun authenticatedModelListUsesTheSuppliedCatalogWithoutLeakingCredentials() {
        withServer(emptyList()) { _, port ->
            val response = request(port, "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer test-key\r\n\r\n")
            assertTrue(response.startsWith("HTTP/1.1 200 OK"))
            assertTrue(response.contains("\"object\":\"list\""))
            assertEquals(-1, response.indexOf("test-key", ignoreCase = true))
        }
    }

    @Test fun invalidCredentialIsRejectedAndUnknownPathIsNotRouted() {
        withServer(emptyList()) { _, port ->
            val host = "Host: 127.0.0.1:$port\r\n"
            val denied = request(port, "GET /v1/models HTTP/1.1\r\n$host\r\n")
            assertTrue(denied.startsWith("HTTP/1.1 401 Unauthorized"))
            val unknown = request(port, "GET /v1/unknown HTTP/1.1\r\n${host}Authorization: Bearer test-key\r\n\r\n")
            assertTrue(unknown.startsWith("HTTP/1.1 404 Not Found"))
        }
    }

    @Test fun duplicateHeadersAndDuplicateJsonKeysAreRejected() {
        withServer(listOf(route())) { _, port ->
            val duplicate = request(port, "GET /v1/models HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer test-key\r\n\r\n")
            assertTrue(duplicate.startsWith("HTTP/1.1 400 Bad Request"))
            val body = "{\"model\":\"provider/model\",\"model\":\"provider/other\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
            val invalidJson = post(port, "/v1/chat/completions", body)
            assertTrue(invalidJson, invalidJson.startsWith("HTTP/1.1 400 Bad Request"))
        }
    }

    @Test fun oversizedRequestIsRejectedBeforeReadingItsBody() {
        withServer(emptyList()) { _, port ->
            val response = request(port, "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer test-key\r\nContent-Type: application/json\r\nContent-Length: 2147483647\r\n\r\n")
            assertTrue(response.startsWith("HTTP/1.1 413 Payload Too Large"))
        }
    }

    @Test fun chatMessagesAndResponsesNonStreamingUseTheSameNexoProvider() {
        var calls = 0
        withServer(listOf(route()), complete = { request, _, emit ->
            calls++
            assertEquals("model", request.config.model)
            emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 4, outputTokens = 2)))
            response("hello")
        }) { _, port ->
            val chat = post(port, "/v1/chat/completions", """{"model":"provider/model","messages":[{"role":"user","content":"hi"}],"temperature":0.2}""")
            assertTrue(chat, chat.startsWith("HTTP/1.1 200 OK"))
            val chatBody = JSONObject(chat.substringAfter("\r\n\r\n"))
            val usage = chatBody.getJSONObject("usage")
            assertEquals(4, usage.getInt("prompt_tokens"))
            assertEquals(2, usage.getInt("completion_tokens"))
            assertEquals(6, usage.getInt("total_tokens"))
            val responses = post(port, "/v1/responses", """{"model":"provider/model","input":"hi"}""")
            assertTrue(responses, responses.contains("\"object\":\"response\""))
            val messages = post(port, "/v1/messages", """{"model":"provider/model","max_tokens":32,"messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(messages, messages.contains("\"type\":\"message\""))
            assertEquals(3, calls)
        }
    }

    @Test fun allThreeStreamingProtocolsEmitSuccessAndUsageTerminals() {
        withServer(listOf(route()), complete = { _, _, emit ->
            emit(ProviderEvent.BlockStart(AssistantBlockKind.TEXT, 0))
            emit(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "hello"))
            emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 4, outputTokens = 2)))
            response("hello")
        }) { _, port ->
            val chat = post(port, "/v1/chat/completions", """{"model":"provider/model","stream":true,"stream_options":{"include_usage":true},"messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(chat, chat.contains("data: [DONE]"))
            assertTrue(chat, chat.contains("\"total_tokens\":6"))
            val responses = post(port, "/v1/responses", """{"model":"provider/model","stream":true,"input":"hi"}""")
            assertTrue(responses, responses.contains("response.output_text.delta"))
            assertTrue(responses, responses.contains("response.completed"))
            val messages = post(port, "/v1/messages", """{"model":"provider/model","max_tokens":32,"stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(messages, messages.contains("event: content_block_delta"))
            assertTrue(messages, messages.contains("event: message_stop"))
            assertTrue(messages, messages.contains("\"output_tokens\":2"))
        }
    }

    @Test fun gatewayRequestHistoryRecordsProtocolLatencyAndOutcomeWithoutPromptText() {
        val history = mutableListOf<Triple<GatewayProtocol, Long, Boolean>>()
        withServer(
            listOf(route()),
            complete = { _, _, _ -> response("private prompt must not appear in history") },
            recordRequest = { _, protocol, usage, duration, succeeded ->
                assertTrue(usage == null || usage.inputTokens == null)
                history += Triple(protocol, duration, succeeded)
            },
        ) { _, port ->
            val response = post(port, "/v1/responses", """{"model":"provider/model","input":"private prompt must not appear in history"}""")
            assertTrue(response, response.contains("private prompt must not appear in history"))
            assertEquals(1, history.size)
            assertEquals(GatewayProtocol.RESPONSES, history.single().first)
            assertTrue(history.single().second >= 1)
            assertTrue(history.single().third)
            assertFalse(history.toString().contains("private prompt"))
        }
    }

    @Test fun upstreamFailureIsNeverReportedAsSuccessfulStreamCompletion() {
        withServer(listOf(route()), complete = { _, _, _ -> throw IllegalStateException("fixture upstream failure") }) { _, port ->
            val chat = post(port, "/v1/chat/completions", """{"model":"provider/model","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(chat, chat.contains("\"type\":\"upstream_error\""))
            assertFalse(chat, chat.contains("data: [DONE]"))
            val responses = post(port, "/v1/responses", """{"model":"provider/model","stream":true,"input":"hi"}""")
            assertTrue(responses, responses.contains("response.failed"))
            assertFalse(responses, responses.contains("response.completed"))
            val messages = post(port, "/v1/messages", """{"model":"provider/model","max_tokens":32,"stream":true,"messages":[{"role":"user","content":"hi"}]}""")
            assertTrue(messages, messages.contains("event: error"))
        }
    }

    @Test fun downstreamDisconnectCancelsTheNexoProviderCall() {
        val cancelled = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val continueGeneration = CountDownLatch(1)
        withServer(listOf(route()), complete = { _, _, emit ->
            entered.countDown()
            emit(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "first"))
            check(continueGeneration.await(2, TimeUnit.SECONDS))
            try { emit(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 0, "tail")) } catch (_: Exception) { }
            cancelled.countDown()
            response("first")
        }) { _, port ->
            val socket = Socket(InetAddress.getByName("127.0.0.1"), port).apply { soTimeout = 3_000 }
            val body = """{"model":"provider/model","stream":true,"messages":[{"role":"user","content":"hi"}]}"""
            socket.getOutputStream().write(httpRequest(port, "/v1/chat/completions", body))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val input = socket.getInputStream()
            val received = StringBuilder()
            while (!received.contains("first")) received.append(input.read().toChar())
            assertTrue(received.contains("HTTP/1.1 200 OK"))
            socket.close()
            continueGeneration.countDown()
            assertTrue("Provider must observe downstream cancellation", cancelled.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun requestOverridesRespectCapabilityAndOutputLimit() = kotlinx.coroutines.runBlocking {
        val route = route()
        val config = ModelConfig(baseUrl = "https://example.invalid/v1", apiKey = "secret", model = "model", systemPrompt = "")
        val builder = NexoGatewayRequest { config }
        val raw = JSONObject("""{"model":"provider/model","temperature":0.4,"max_tokens":80,"messages":[{"role":"user","content":"hi"}]}""")
        val built = builder.build(JSONObject(AllInProtocol.normalizeChatRequest(raw.toString())), route)
        assertEquals(80, built.budgetOutputTokenCeiling)
        assertEquals(0.4, JSONObject(built.config.extraBodyJson).getDouble("temperature"), 0.0001)
        val toolDisabled = route.copy(supportsTools = false)
        try {
            builder.build(JSONObject("""{"model":"provider/model","tools":[{"type":"function","function":{"name":"f","parameters":{"type":"object"}}}],"messages":[{"role":"user","content":"hi"}]}"""), toolDisabled)
            throw AssertionError("Must reject tools the selected model does not support")
        } catch (failure: GatewayRequestException) {
            assertEquals("unsupported_capability", failure.type)
        }
    }

    private fun route(): GatewayModelRoute = GatewayModelRoute(
        id = "provider/model",
        name = "Model",
        providerId = "provider",
        providerName = "Provider",
        modelId = "model",
        supportsTools = true,
    )

    private fun response(content: String) = ProviderResponse(JSONObject()
        .put("role", "assistant").put("content", content).put("finish_reason", "stop"))

    private fun withServer(
        catalog: List<GatewayModelRoute>,
        complete: (ProviderRequest, ModelCallControl, (ProviderEvent) -> Unit) -> ProviderResponse = { _, _, _ -> response("hello") },
        recordRequest: (GatewayModelRoute, GatewayProtocol, AgentTokenUsage?, Long, Boolean) -> Unit = { _, _, _, _, _ -> },
        heartbeatIntervalMs: Long = 15_000,
        block: (NexoGatewayHttpServer, Int) -> Unit,
    ) {
        val server = NexoGatewayHttpServer(
            authorized = { it == "test-key" },
            modelCatalog = { catalog },
            requestBuilder = NexoGatewayRequest {
                ModelConfig(baseUrl = "https://example.invalid/v1", apiKey = "provider-secret", model = it.modelId, systemPrompt = "")
            },
            completeProvider = { request, control, onEvent -> complete(request, control, onEvent) },
            recordRequest = recordRequest,
            heartbeatIntervalMs = heartbeatIntervalMs,
        )
        try { block(server, server.start(0)) } finally { server.close() }
    }

    private fun post(port: Int, path: String, body: String): String = request(
        port, String(httpRequest(port, path, body), StandardCharsets.UTF_8),
    )

    private fun httpRequest(port: Int, path: String, body: String) = (
        "POST $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer test-key\r\n" +
            "Content-Type: application/json\r\nContent-Length: ${body.toByteArray(StandardCharsets.UTF_8).size}\r\n\r\n$body"
        ).toByteArray(StandardCharsets.UTF_8)

    private fun request(port: Int, raw: String): String = Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
        socket.soTimeout = 3_000
        socket.getOutputStream().write(raw.toByteArray(StandardCharsets.UTF_8))
        socket.shutdownOutput()
        socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
    }
}
