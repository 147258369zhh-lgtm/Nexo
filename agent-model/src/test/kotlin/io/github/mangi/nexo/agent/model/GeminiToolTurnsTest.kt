package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiToolTurnsTest {
    private fun user(value: String) = JSONObject().put("role", "user").put("content", value)
    private fun tool(id: String, value: String) =
        JSONObject().put("role", "tool").put("tool_call_id", id).put("content", value)

    private fun batch(markStart: Boolean = true): JSONArray {
        val assistant = JSONObject().put("role", "assistant").put("content", "")
            .put("tool_calls", JSONArray("""[{"id":"a"},{"id":"b"}]"""))
        GeminiEphemeralState.attachSteps(assistant, JSONArray("""[
            {"type":"thought","signature":"opaque"},
            {"type":"function_call","name":"lookup","id":"a","arguments":{}},
            {"type":"function_call","name":"lookup","id":"b","arguments":{}}
        ]"""))
        GeminiEphemeralState.attachVertexParts(assistant, JSONArray("""[
            {"functionCall":{"name":"lookup","id":"vendor-a","args":{}},"thoughtSignature":"opaque"},
            {"functionCall":{"name":"lookup","id":"vendor-b","args":{}}}
        ]"""))
        val first = user("task")
        if (markStart) GeminiEphemeralState.markRunStart(first)
        return JSONArray().put(first).put(assistant).put(user("first correction"))
            .put(tool("b", """{"ok":false}""")).put(user("second correction")).put(tool("a", "A"))
    }

    @Test fun interactionsKeepSignedBatchTogetherAndRestoreSameNameResultsInCallOrder() {
        for (markStart in listOf(true, false)) {
            val source = batch(markStart)
            val original = source.toString()
            val input = GeminiInteractionHistory.input(source)
            assertEquals(original, source.toString())
            assertEquals(listOf("user_input", "thought", "function_call", "function_call", "function_result",
                "function_result", "user_input", "user_input"),
                (0 until input.length()).map { input.getJSONObject(it).getString("type") })
            assertEquals("opaque", input.getJSONObject(1).getString("signature"))
            assertEquals("a", input.getJSONObject(4).getString("call_id"))
            assertEquals("A", input.getJSONObject(4).getString("result"))
            assertEquals("b", input.getJSONObject(5).getString("call_id"))
            assertTrue(input.getJSONObject(5).getBoolean("is_error"))
            assertEquals("first correction", input.getJSONObject(6).getJSONArray("content").getJSONObject(0).getString("text"))
            assertEquals("second correction", input.getJSONObject(7).getJSONArray("content").getJSONObject(0).getString("text"))
        }
    }

    @Test fun vertexKeepsVendorIdsAndSteeringOutsideFunctionResponseParts() {
        val source = batch()
        val original = source.toString()
        val contents = VertexContentHistory.contents(source)
        assertEquals(original, source.toString())
        assertEquals(4, contents.length())
        val calls = contents.getJSONObject(1).getJSONArray("parts")
        assertEquals("opaque", calls.getJSONObject(0).getString("thoughtSignature"))
        val responses = contents.getJSONObject(2).getJSONArray("parts")
        assertEquals(2, responses.length())
        assertEquals("vendor-a", responses.getJSONObject(0).getJSONObject("functionResponse").getString("id"))
        assertEquals("A", responses.getJSONObject(0).getJSONObject("functionResponse").getJSONObject("response").getString("result"))
        assertEquals("vendor-b", responses.getJSONObject(1).getJSONObject("functionResponse").getString("id"))
        val steering = contents.getJSONObject(3).getJSONArray("parts")
        assertEquals("first correction", steering.getJSONObject(0).getString("text"))
        assertEquals("second correction", steering.getJSONObject(1).getString("text"))
    }

    @Test fun incompleteOrAmbiguousBatchesRemainHistoryWithoutFabricatedToolResponses() {
        val missing = batch().apply { remove(length() - 1) }
        val duplicate = batch().put(tool("a", "another A"))
        for (messages in listOf(missing, duplicate)) {
            val input = GeminiInteractionHistory.input(messages)
            assertFalse((0 until input.length()).any {
                input.getJSONObject(it).getString("type") in setOf("function_call", "function_result")
            })
            assertFalse(VertexContentHistory.contents(messages).toString().contains("functionResponse"))
            assertTrue(input.toString().contains("first correction"))
            assertTrue(input.toString().contains("second correction"))
        }
    }
}
