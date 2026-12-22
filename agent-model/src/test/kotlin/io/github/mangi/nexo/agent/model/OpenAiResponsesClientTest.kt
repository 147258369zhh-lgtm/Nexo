package io.github.mangi.nexo.agent.model

import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OpenAiResponsesClientTest {
    @Test
    fun requestKeepsOwnedPrivacyAndInputFieldsWhileApplyingModelPolicy() {
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "question"))
        val body = OpenAiResponsesRequest.build(
            OpenAiResponsesRequestOptions(
                model = "fixture-model",
                instructions = "use evidence",
                extraBodyJson = """{"stream":false,"store":true,"previous_response_id":"old","model":"other"}""",
                mergeCustomBody = { it.put("instructions", "override").put("tool_choice", "required") },
                applyModelPolicy = { it.put("reasoning", JSONObject().put("effort", "low")) },
            ),
            messages,
            JSONArray(),
        )
        val request = OpenAiResponsesClient.request(
            "https://relay.example.test/v1/",
            OpenAiResponsesClient.headers("fixture-key") { it.set("X-Trace", "fixture") },
            body,
        )
        val sent = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        assertEquals("https://relay.example.test/v1/responses", request.url.toString())
        assertEquals("POST", request.method)
        assertEquals("Bearer fixture-key", request.header("Authorization"))
        assertEquals("text/event-stream, application/json", request.header("Accept"))
        assertEquals("fixture", request.header("X-Trace"))
        assertEquals("fixture-model", sent.getString("model"))
        assertEquals("use evidence", sent.getString("instructions"))
        assertEquals("question", sent.getJSONArray("input").getJSONObject(0).getString("content"))
        assertTrue(sent.getBoolean("stream"))
        assertFalse(sent.getBoolean("store"))
        assertFalse(sent.has("tool_choice"))
        assertFalse(sent.has("previous_response_id"))
        assertEquals("low", sent.getJSONObject("reasoning").getString("effort"))
    }

    @Test
    fun developerMessageIsEmittedAsDeveloperRoleInInputAndNotDuplicatedInInstructions() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "sys-rule"))
            .put(JSONObject().put("role", "developer").put("content", "dev-rule"))
            .put(JSONObject().put("role", "user").put("content", "question"))
        val instructions = OpenAiRequestMessages.responsesInstructions(messages)
        assertEquals("sys-rule", instructions)
        val body = OpenAiResponsesRequest.build(
            OpenAiResponsesRequestOptions(model = "fixture-model", instructions = instructions),
            messages,
            JSONArray(),
        )
        val input = body.getJSONArray("input")
        assertEquals(2, input.length())
        assertEquals("developer", input.getJSONObject(0).getString("role"))
        assertEquals("dev-rule", input.getJSONObject(0).getString("content"))
        assertEquals("user", input.getJSONObject(1).getString("role"))
    }

    @Test
    fun jsonAndSseHaveTheSameFinalOutputAndCompletionEvents() {
        val terminal = """{"status":"completed","output":[{"type":"message","id":"msg_1","role":"assistant","content":[{"type":"output_text","text":"Answer"}]}],"usage":{"input_tokens":7,"output_tokens":3}}"""
        val event = """{"type":"response.completed","response":$terminal}"""
        val sseEvents = mutableListOf<ProviderEvent>()
        val jsonEvents = mutableListOf<ProviderEvent>()
        val sse = response(200, "text/event-stream", "data: $event\n\n").use {
            OpenAiResponsesClient.consume(it, { true }, {}, { _, _ -> error("unexpected HTTP failure") }, sseEvents::add)
        }
        val json = response(200, "application/json; charset=utf-8", terminal).use {
            OpenAiResponsesClient.consume(it, { error("content type selects JSON") }, {},
                { _, _ -> error("unexpected HTTP failure") }, jsonEvents::add)
        }
        val mislabeled = response(200, "application/json", ": keepalive\n\ndata: $event\n\n").use {
            OpenAiResponsesClient.consume(it, { true }, {}, { _, _ -> error("unexpected HTTP failure") }, {})
        }
        assertEquals(json.assistantMessage.toString(), mislabeled.assistantMessage.toString())
        assertEquals(json.assistantMessage.toString(), sse.assistantMessage.toString())
        assertEquals("Answer", sse.assistantMessage.getString("content"))
        assertEquals(AssistantStopReason.END_TURN, sse.stopReason)
        assertEquals(jsonEvents, sseEvents)
        assertEquals(ProviderEvent.ResponseHeaders(200), sseEvents.first())
        assertEquals(7, sseEvents.filterIsInstance<ProviderEvent.Usage>().single().usage.inputTokens)
        assertEquals(ProviderEvent.Completed("stop"), sseEvents.last())
    }

    @Test
    fun classifiesHttpErrorsAfterGivingTheAppItsCompatibilityDecision() {
        val events = mutableListOf<ProviderEvent>()
        val parameterError = """{"error":{"type":"invalid_request_error","param":"reasoning"}}"""
        val retry = IllegalStateException("fixture compatibility decision")
        val actual = assertThrows(IllegalStateException::class.java) {
            response(400, "application/json", parameterError).use {
                OpenAiResponsesClient.consume(it, { error("failure has no successful body") }, {}, { status, body ->
                    assertEquals(400, status)
                    assertEquals(parameterError, body)
                    assertEquals(0, events.filterIsInstance<ProviderEvent.Usage>().single().usage.outputTokens)
                    throw retry
                }, events::add)
            }
        }
        assertSame(retry, actual)
        assertEquals(ProviderEvent.ResponseHeaders(400), events.first())
        assertFalse(events.any { it is ProviderEvent.Completed })

        val failure = assertThrows(AgentModelFailure::class.java) {
            response(429, "application/json", "{}", retryAfter = "3").use {
                OpenAiResponsesClient.consume(it, { true }, {}, { _, _ -> }, {})
            }
        }
        assertEquals("HTTP_429", failure.code)
        assertEquals(3_000L, failure.retryAfterMs)
    }

    private fun response(code: Int, type: String, body: String, retryAfter: String? = null): Response {
        val request = OpenAiResponsesClient.request(
            "https://relay.example.test/v1",
            OpenAiResponsesClient.headers("") {},
            JSONObject(),
        )
        return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture").code(code)
            .header("Content-Type", type)
            .apply { retryAfter?.let { header("Retry-After", it) } }
            .body(body.toResponseBody()).build()
    }
}
