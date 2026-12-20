package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.ProviderTypes
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VertexGenerateContentTest {
    private val standard = VertexEndpoint.standardBase("cloud-project", "us-central1")
    private val config = ModelConfig(
        providerType = ProviderTypes.GEMINI, baseUrl = standard, apiKey = "fixture-cloud-key",
        model = "gemini-3-flash-preview", systemPrompt = "test", contextWindow = 1_048_576,
        autoCompactionEnabled = false, geminiEndpointMode = GeminiEndpointMode.VERTEX_STANDARD,
    )
    private val signedCall = """{"candidates":[{"content":{"parts":[{"functionCall":{"id":"provider-id","name":"get_current_context","args":{}},"thoughtSignature":"opaque-test-signature"}]}}]}"""
    private val stop = """{"candidates":[{"finishReason":"STOP"}]}"""

    @Test fun buildsCanonicalRoutesAndRejectsForeignDestinations() {
        assertEquals("https://us-central1-aiplatform.googleapis.com/v1/projects/cloud-project/locations/us-central1", standard)
        assertEquals("https://aiplatform.googleapis.com/v1/projects/123456789/locations/global", VertexEndpoint.standardBase("123456789", ""))
        assertEquals("https://aiplatform.eu.rep.googleapis.com/v1/projects/cloud-project/locations/eu", VertexEndpoint.standardBase("cloud-project", "EU"))
        assertEquals("$standard/publishers/google/models/gemini-3-flash-preview:streamGenerateContent?alt=sse",
            VertexEndpoint.url(GeminiEndpointMode.VERTEX_STANDARD, standard, "models/gemini-3-flash-preview", true))
        assertEquals("https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash-image:generateContent",
            VertexEndpoint.url(GeminiEndpointMode.VERTEX_EXPRESS, VertexEndpoint.EXPRESS_BASE, "gemini-2.5-flash-image", false))
        listOf("http://wrong.invalid/v1", standard.replace("googleapis.com", "wrong.invalid"), "$standard?key=old", "$standard#extra").forEach { wrong ->
            assertThrows(IllegalArgumentException::class.java) {
                VertexGenerateContentProvider.completeWithClient(request(config.copy(baseUrl = wrong)), AgentRunController(), {},
                    OkHttpClient.Builder().addInterceptor { error("invalid route must not send credentials") }.build())
            }
        }
        assertSame(GeminiInteractionsProvider, ProviderClientFactory.transport(config.copy(geminiEndpointMode = "")))
        assertSame(VertexGenerateContentProvider, ProviderClientFactory.transport(config))
    }

    @Test fun streamsSignedToolCallAndReplaysTheOriginalFunctionResponse() {
        val bodies = mutableListOf<JSONObject>()
        val calls = mutableListOf<String>()
        val usage = mutableListOf<io.github.mangi.nexo.agent.runtime.AgentTokenUsage>()
        val fake = stub { http ->
            assertEquals("fixture-cloud-key", http.header("x-goog-api-key"))
            assertNull(http.header("Authorization"))
            assertEquals("sse", http.url.queryParameter("alt"))
            val buffer = Buffer(); http.body!!.writeTo(buffer)
            bodies += JSONObject(buffer.readUtf8())
            if (bodies.size == 1) sse(signedCall, stop) else sse(
                """{"candidates":[{"content":{"parts":[{"text":"已完成"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10}}""",
                """{"usageMetadata":{"totalTokenCount":115,"thoughtsTokenCount":5,"cachedContentTokenCount":40}}""",
            )
        }
        val result = AgentModelClient.complete(config, "本轮任务", AgentToolProtocol.ToolExecutor {
            calls += it.name
            AgentToolProtocol.ToolResult("""{"ok":true,"source":"fixture"}""")
        }, provider = client(fake) { event -> if (event is ProviderEvent.Usage) usage += event.usage })
        assertEquals(listOf("get_current_context"), calls)
        assertEquals(2, bodies.size)
        val turns = bodies[1].getJSONArray("contents")
        assertEquals("opaque-test-signature", turns.getJSONObject(1).getJSONArray("parts").getJSONObject(0).getString("thoughtSignature"))
        val response = turns.getJSONObject(2).getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
        assertEquals("provider-id", response.getString("id"))
        assertEquals("get_current_context", response.getString("name"))
        assertEquals("fixture", response.getJSONObject("response").getString("source"))
        assertFalse(AgentConversationCodec.encodeTranscriptForStorage(result.transcript).contains("opaque-test-signature"))
        assertEquals(15, usage.single().outputTokens)
        assertEquals(40, usage.single().cachedTokens)
    }

    @Test fun interruptedOrInvalidStreamDoesNotExecuteAnyTool() {
        val endings = listOf(sse(signedCall), sse(signedCall) + "data: $stop\n", sse(signedCall.replace("thoughtSignature", "notASignature"), stop),
            sse(signedCall.replace("\"args\":{}", "\"partialArgs\":[],\"willContinue\":true"), stop))
        for (stream in endings) {
            val failure = assertThrows(AgentModelExecutionException::class.java) {
                AgentModelClient.complete(config, "本轮任务", AgentToolProtocol.ToolExecutor { error("partial call must not run") },
                    provider = client(stub { stream }))
            }
            assertTrue(failure.cause is AgentModelFailure)
        }
    }

    @Test fun capsOutputAndDoesNotForwardCustomCredentialOrTools() {
        val tools = JSONArray().put(JSONObject("""{"type":"function","function":{"name":"get_current_context","parameters":{"type":"object"}}}"""))
        val request = request(config.copy(customHeaders = listOf(CustomHeader("Authorization", "not-for-vertex")),
            extraBodyJson = """{"tools": [{"googleSearch":{}}], "generationConfig":{"candidateCount":7,"maxOutputTokens":99999}}"""))
            .copy(tools = tools, budgetOutputTokenCeiling = 128, contextOutputTokenCeiling = 64)
        VertexGenerateContentProvider.completeWithClient(request, AgentRunController(), {}, stub { http ->
            val buffer = Buffer(); http.body!!.writeTo(buffer)
            val body = JSONObject(buffer.readUtf8())
            val generation = body.getJSONObject("generationConfig")
            assertEquals(1, generation.getInt("candidateCount")); assertEquals(64, generation.getInt("maxOutputTokens"))
            assertFalse(body.getJSONArray("tools").getJSONObject(0).has("googleSearch"))
            assertNull(http.header("Authorization"))
            sse("""{"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""")
        })
    }

    private fun request(config: ModelConfig) = ProviderRequest(config,
        JSONArray().put(AgentConversationCodec.userTextMessage("test")), JSONArray())
    private fun sse(vararg frames: String) = frames.joinToString("") { "data: $it\n\n" }
    private fun stub(reply: (okhttp3.Request) -> String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).message("fixture").code(200)
            .body(reply(chain.request()).toResponseBody("text/event-stream".toMediaType())).build()
    }.build()
    private fun client(base: OkHttpClient, observe: (ProviderEvent) -> Unit = {}) = object : AgentProviderClient {
        override val id = "vertex-test"
        override val capabilities = VertexGenerateContentProvider.capabilities
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit) =
            VertexGenerateContentProvider.completeWithClient(request, runController, { observe(it); onEvent(it) }, base)
    }
}
