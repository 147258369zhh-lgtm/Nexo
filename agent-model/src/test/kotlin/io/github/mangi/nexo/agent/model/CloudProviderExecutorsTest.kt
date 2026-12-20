package io.github.mangi.nexo.agent.model

import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudProviderExecutorsTest {
    private fun baseConfig(
        baseUrl: String = "https://example.invalid/v1",
        providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    ) = ModelConfig(
        providerId = "test-provider",
        providerType = providerType,
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = baseUrl,
        apiKey = "test-key",
        model = "test-model",
        systemPrompt = "You are Nexo",
        openAiEndpointMode = endpointMode,
    )

    @Test
    fun genericErrorsDoNotTriggerCompatibilityRetry() {
        val request = JSONObject("""{"reasoning_effort":"high","stream_options":{"include_usage":true}}""")
        assertFalse(OpenAiChatCompletionsExecutor.shouldRetryWithConservativePayload("internal server error", request))
        assertFalse(OpenAiChatCompletionsExecutor.shouldRetryWithConservativePayload("invalid message", request))
        assertEquals(request.toString(), OpenAiResponsesExecutor.conservativePayload(request, "internal server error").toString())
    }

    @Test
    fun toolCompatibilityRequiresAnExplicitRejection() {
        val request = JSONObject("""{"tools":[{"type":"function"}],"tool_choice":"auto"}""")
        assertTrue(OpenAiChatCompletionsExecutor.shouldRetryWithConservativePayload("tools are not supported", request))
        assertFalse(OpenAiChatCompletionsExecutor.shouldRetryWithConservativePayload("invalid tool result", request))
        val repaired = OpenAiChatCompletionsExecutor.conservativePayload(request, "tools are not supported")
        assertTrue(repaired.has("tools"))
        assertFalse(repaired.has("tool_choice"))
        assertFalse(OpenAiChatCompletionsExecutor.payloadWithoutTools(repaired, "tools are not supported")!!.has("tools"))
        assertEquals(null, OpenAiChatCompletionsExecutor.payloadWithoutTools(request, "tool_choice is not supported"))
    }

    @Test
    fun thinkingRejectionPreservesOtherRequestFields() {
        val request = JSONObject("""{"reasoning_effort":"high","stream_options":{"include_usage":true},"tool_choice":"auto","messages":[{"role":"developer","content":"keep"}]}""")
        val repaired = OpenAiChatCompletionsExecutor.conservativePayload(request, "unsupported reasoning_effort and tool_choice")
        assertFalse(repaired.has("reasoning_effort"))
        assertTrue(repaired.has("stream_options"))
        assertEquals("auto", repaired.getString("tool_choice"))
        assertEquals("developer", repaired.getJSONArray("messages").getJSONObject(0).getString("role"))
        assertTrue(request.has("reasoning_effort"))
    }

    @Test
    fun responsesThinkingRejectionPreservesOtherFields() {
        val request = JSONObject("""{"reasoning":{"effort":"high"},"store":false,"tool_choice":"auto"}""")
        val repaired = OpenAiResponsesExecutor.conservativePayload(request, "unsupported reasoning and tool_choice")
        assertFalse(repaired.has("reasoning"))
        assertTrue(repaired.has("store"))
        assertEquals("auto", repaired.getString("tool_choice"))
    }

    @Test
    fun projectsShorthandUnionWithoutMutatingToolCatalog() {
        val catalog = JSONArray("""[{"type":"function","function":{"name":"find","parameters":{"type":"object","properties":{"value":{"type":["string","null"]}}}}}]""")
        val original = catalog.toString()
        val sanitized = AgentToolSchema.sanitizeFunctionCatalog(catalog)
        val projected = ProviderToolSchemas.projectUnionTypes(sanitized)
        val value = projected.getJSONObject(0).getJSONObject("function").getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("value")
        assertFalse(value.has("type"))
        assertEquals("string", value.getJSONArray("anyOf").getJSONObject(0).getString("type"))
        assertEquals("null", value.getJSONArray("anyOf").getJSONObject(1).getString("type"))
        assertEquals(original, catalog.toString())
    }

    @Test
    fun conservativePayloadStripsInvalidThinkingSignatureAndDeveloperRole() {
        val payload = JSONObject()
            .put("model", "claude-sonnet")
            .put("stream_options", JSONObject().put("include_usage", true))
            .put("reasoning_effort", "high")
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "developer").put("content", "Follow rules"))
                .put(JSONObject().put("role", "assistant").put("reasoning_content", "bad").put("content", JSONArray()
                    .put(JSONObject().put("type", "thinking").put("thinking", "secret"))
                    .put(JSONObject().put("type", "text").put("text", "Answer")))))

        val stripped = OpenAiChatCompletionsExecutor.conservativePayload(
            payload,
            """{"error":{"message":"invalid signature in thinking block; developer role unsupported"}}""",
        )
        assertFalse(stripped.has("reasoning_effort"))
        val msgs = stripped.getJSONArray("messages")
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        val assistant = msgs.getJSONObject(1)
        assertFalse(assistant.has("reasoning_content"))
        assertEquals(1, assistant.getJSONArray("content").length())
        assertEquals("text", assistant.getJSONArray("content").getJSONObject(0).getString("type"))
    }

    @Test
    fun openAiChatExecutorRetriesCompat400AndSucceedsOverLoopback() {
        val attempts = AtomicInteger(0)
        val keys = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { ex ->
            val body = ex.requestBody.bufferedReader().use { it.readText() }
            keys += JSONObject(body).optString("prompt_cache_key")
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) {
                val err = """{"error":{"message":"unknown parameter stream_options"}}""".toByteArray()
                ex.sendResponseHeaders(400, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                assertFalse("Retry must strip stream_options", JSONObject(body).has("stream_options"))
                val ok = """{"id":"chat-1","choices":[{"message":{"role":"assistant","content":"hello from retry"},"finish_reason":"stop"}]}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, ok.size.toLong())
                ex.responseBody.use { it.write(ok) }
            }
            ex.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/v1/chat/completions"
            val config = baseConfig(baseUrl = "http://127.0.0.1:${server.address.port}/v1")
            val request = ProviderRequest(
                config = config,
                messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
                tools = JSONArray(),
                sessionId = "stable-private-session",
            )
            val client = ModelHttpTransportPolicy.forEndpoint(OkHttpClient(), url)
            val control = SimpleModelCallControl()
            val response = OpenAiChatCompletionsExecutor.complete(
                request = request,
                runController = control,
                url = url,
                client = client,
                headers = OpenAiChatCompletionsClient.headers(config.apiKey) {},
                executeHttp = { c, pid, auth, req, ctrl, retry, consume ->
                    ModelAuthorizedHttp.execute(c, pid, auth, req, ctrl, { _, _, _, _ -> "" }, onAuthenticationRetry = retry, consume = consume)
                },
                onEvent = {},
            )
            assertEquals(2, attempts.get())
            assertTrue(keys.first().isNotBlank())
            assertFalse(keys.first().contains("stable-private-session"))
            assertEquals(listOf(keys.first(), keys.first()), keys.toList())
            assertEquals("hello from retry", response.assistantMessage.optString("content"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun transportPolicyEnforcesHttp11ForGoogleApisAndBlocksRemoteCleartext() {
        val base = OkHttpClient()
        val gfe = ModelHttpTransportPolicy.forEndpoint(base, "https://generativelanguage.googleapis.com/v1beta/models")
        assertEquals(listOf(Protocol.HTTP_1_1), gfe.protocols)

        val other = ModelHttpTransportPolicy.forEndpoint(base, "https://api.openai.com/v1/chat/completions")
        assertTrue(other.protocols.size >= 1 && other === base)

        val rejected = runCatching {
            ModelHttpTransportPolicy.forEndpoint(base, "http://api.example.com/v1/chat/completions", allowInsecureHttp = false)
        }.exceptionOrNull()
        assertNotNull(rejected)
    }

    @Test
    fun headersAndBodyMergeAndAnthropicBuilderWorkInAgentModel() {
        val builder = Headers.Builder()
        ProviderRequestHeaders.mergeInto(
            builder = builder,
            baseUrl = "https://api.openai.com/v1",
            customHeaders = listOf(CustomHeader("X-Test", "ok"), CustomHeader("Authorization", "blocked")),
            authMode = ProviderAuthModes.API_KEY,
        )
        val headers = builder.build()
        assertEquals("ok", headers["X-Test"])
        assertEquals("Nexo", headers["User-Agent"])
        assertEquals(null, headers["Authorization"])

        val config = baseConfig(providerType = ProviderTypes.ANTHROPIC).copy(
            customBody = listOf(CustomBody("temperature", JsonPrimitive(0.2))),
        )
        val anthropicBody = AnthropicMessagesExecutor.buildRequestJson(
            config = config,
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hello")),
            tools = JSONArray(),
        )
        assertEquals(0.2, anthropicBody.getDouble("temperature"), 0.001)
    }
}
