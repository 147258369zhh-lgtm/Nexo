package io.github.mangi.nexo.agent.model

import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OpenAiChatCompletionsClientTest {
    @Test
    fun decodersKeepProviderIdWhenAResultCollidesWithHistory() {
        val call = """{"id":"wire-id","type":"function","function":{"name":"fixture_tool","arguments":"{}"}}"""
        val streamedCall = JSONObject(call).put("index", 0)
        val fixtures = listOf(
            "application/json" to """{"choices":[{"message":{"tool_calls":[$call]},"finish_reason":"tool_calls"}]}""",
            "text/event-stream" to ("""data: {"choices":[{"delta":{"tool_calls":[$streamedCall]},"finish_reason":"tool_calls"}]}""" +
                "\n\ndata: [DONE]\n\n"),
        )
        val payload = JSONObject().put("stream", true)
        val request = OpenAiChatCompletionsClient.request(
            "https://relay.example.test/v1/chat/completions",
            OpenAiChatCompletionsClient.headers("fixture") {},
            payload,
        )
        for ((type, body) in fixtures + ("application/json" to (": keepalive\n\n" + fixtures.last().second))) {
            val events = mutableListOf<ProviderEvent>()
            val parsed = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", type).body(body.toResponseBody()).build().use { response ->
                    OpenAiChatCompletionsClient.consume(response, payload, setOf("wire-id"), {}, { _, _ -> }, events::add)
                }
            val decoded = parsed.assistantMessage.getJSONArray("tool_calls").getJSONObject(0)
            assertNotEquals("wire-id", decoded.getString("id"))
            assertEquals("wire-id", decoded.getString(PROVIDER_TOOL_CALL_ID_KEY))
            assertEquals(decoded.getString("id"), events.filterIsInstance<ProviderEvent.BlockEnd>().single().blockId)
            assertEquals(AssistantStopReason.TOOL_USE, parsed.stopReason)
            assertEquals(ProviderEvent.ResponseHeaders(200), events.first())
            assertEquals(ProviderEvent.Completed("tool_calls"), events.last())
        }
    }
}
