package io.github.mangi.nexo.agent.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class OpenAiStreamTerminationTest {
    private val text = """data: {"choices":[{"delta":{"content":"partial"}}]}""" + "\n\n"
    private val tool = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read_file","arguments":"{}"}}]}}]}""" + "\n\n"

    private fun decode(body: String, events: MutableList<ProviderEvent> = mutableListOf()) =
        OpenAiChatCompletionsDecoder.readStreaming(body.byteInputStream(), {}, emptySet(), events::add)

    @Test fun unconfirmedEofKeepsPartialDeltasButCannotCompleteTextOrTools() {
        for (body in listOf(text, tool)) {
            val events = mutableListOf<ProviderEvent>()
            val failure = assertThrows(AgentModelFailure::class.java) { decode(body, events) }
            assertEquals("STREAM_INCOMPLETE", failure.code)
            assertFalse(failure.retryable)
            assertTrue(events.any { it is ProviderEvent.BlockDelta })
            assertFalse(events.any { it is ProviderEvent.BlockEnd || it is ProviderEvent.Completed })
        }
    }

    @Test fun acceptsExplicitTerminalOrDoneAndRejectsEmptyStream() {
        assertEquals("partial", decode(text + "data: [DONE]\n\n").getString("content"))
        for (reason in listOf("stop", "length")) {
            val end = """data: {"choices":[{"delta":{},"finish_reason":"$reason"}]}""" + "\n\n"
            assertEquals(reason, decode(text + end).getString("finish_reason"))
        }
        for (body in listOf("", ": ping\n\n")) {
            assertEquals("STREAM_INCOMPLETE", assertThrows(AgentModelFailure::class.java) { decode(body) }.code)
        }
    }

    @Test fun gatewayInterruptionIsNonRetryableOnBothTransports() {
        val envelope = """{"error":{"code":"stream_incomplete","type":"api_error","message":"interrupted"}}"""
        val stream = assertThrows(AgentModelFailure::class.java) { decode(text + "data: $envelope\n\n") }
        for (failure in listOf(stream, AgentModelFailure.http(502, envelope))) {
            assertEquals("STREAM_INCOMPLETE", failure.code)
            assertFalse(failure.retryable)
        }
    }
}
