package io.github.mangi.nexo.agent.model

import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ThinkingRetryWireTest {
    @Test
    fun geminiRetriesOnceWithoutThinkingAndReleasesEachBinding() {
        val bodies = mutableListOf<JSONObject>()
        var closed = 0
        val client = client { body ->
            bodies += body
            assertEquals(bodies.size - 1, closed)
            if (bodies.size == 1) 400 to error("Unknown field: thinking_level")
            else 422 to error("Unknown field: thinking_summaries")
        }
        val failure = assertThrows(AgentModelFailure::class.java) {
            gemini(client) { AutoCloseable { closed++ } }
        }
        assertEquals("HTTP_422", failure.code)
        assertEquals(2, bodies.size)
        val first = bodies[0].getJSONObject("generation_config")
        val second = bodies[1].getJSONObject("generation_config")
        assertTrue(first.has("thinking_level"))
        assertTrue(first.has("thinking_summaries"))
        assertFalse(second.has("thinking_level"))
        assertFalse(second.has("thinking_summaries"))
        assertEquals(2, closed)
    }

    @Test
    fun geminiDoesNotRetryUnrelatedErrors() {
        var calls = 0
        var closed = 0
        val client = client { calls++; 400 to error("Unknown field: temperature") }
        assertThrows(AgentModelFailure::class.java) { gemini(client) { AutoCloseable { closed++ } } }
        assertEquals(1, calls)
        assertEquals(1, closed)
    }

    @Test
    fun anthropicRetriesWithoutThinkingAndReadsSse() {
        val bodies = mutableListOf<JSONObject>()
        var closed = 0
        val client = client { body ->
            bodies += body
            assertEquals(bodies.size - 1, closed)
            if (bodies.size == 1) 400 to error("Unknown field: thinking")
            else 200 to listOf(
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Answer"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
                """{"type":"message_stop"}""",
            ).joinToString("") { "data: $it\n\n" }
        }
        val response = anthropic(client) { AutoCloseable { closed++ } }
        assertEquals("Answer", response.assistantMessage.getString("content"))
        assertEquals(2, bodies.size)
        assertTrue(bodies[0].has("thinking"))
        assertFalse(bodies[1].has("thinking"))
        assertFalse(bodies[1].optJSONObject("output_config")?.has("effort") ?: false)
        assertEquals(2, closed)
    }

    @Test
    fun anthropicDoesNotRetryUnrelatedErrors() {
        var calls = 0
        var closed = 0
        val client = client { calls++; 400 to error("Unknown field: metadata") }
        assertThrows(AgentModelFailure::class.java) { anthropic(client) { AutoCloseable { closed++ } } }
        assertEquals(1, calls)
        assertEquals(1, closed)
    }

    private fun client(reply: (JSONObject) -> Pair<Int, String>) = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val body = JSONObject(Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8())
            val (code, response) = reply(body)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(code).body(response.toResponseBody()).build()
        }.build()

    private fun error(message: String) = JSONObject().put("error", JSONObject().put("message", message)).toString()

    private fun gemini(client: OkHttpClient, register: (() -> Unit) -> AutoCloseable) =
        GeminiInteractionsClient.complete(
            baseUrl = "https://gemini.example.test/v1beta", apiKey = "fixture",
            additionalHeaders = Headers.Builder().build(),
            options = GeminiInteractionsRequestOptions("gemini-fixture", thinkingLevel = "low", supportsThinkingLevel = true),
            messages = messages(), tools = JSONArray(), budgetCeiling = null, contextCeiling = null,
            clientForEndpoint = { client }, registerCancellation = register, checkActive = {}, onEvent = {},
        )

    private fun anthropic(client: OkHttpClient, register: (() -> Unit) -> AutoCloseable) =
        AnthropicMessagesClient.complete(
            config = AnthropicMessagesCallConfig(
                "https://relay.example.test/", "fixture", "2023-06-01",
                AnthropicMessagesRequestOptions("claude-opus-5-5") { body ->
                    body.put("thinking", JSONObject().put("type", "enabled").put("budget_tokens", 4096))
                    body.put("output_config", JSONObject().put("effort", "high"))
                },
            ),
            messages = messages(), tools = JSONArray(), budgetCeiling = null, contextCeiling = null,
            configureHeaders = {}, clientForEndpoint = { client }, registerCancellation = register,
            checkActive = {}, onEvent = {},
        )

    private fun messages() = JSONArray().put(JSONObject().put("role", "user").put("content", "question"))
}
