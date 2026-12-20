package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpServerSetting
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class McpElicitationFormTest {
    private val form = McpElicitationForm(McpServerSetting("local", "test", "https://example.test"))
    private fun params(properties: JSONObject) = JSONObject().put("requestedSchema",
        JSONObject().put("type", "object").put("properties", properties))

    @Test fun projectsSimpleAlternativesAndBoundsWithoutRunningServerPatterns() {
        val properties = JSONObject("""{"code":{"pattern":"(a+)+$","allOf":[{"minLength":2},{"maxLength":5}]},
            "style":{"anyOf":[{"const":"a"},{"const":"b","title":"B"}]}}""")
        val result = form.handle(params(properties), null, null) { _, request ->
            val fields = request.getJSONArray("questions")
            val code = (0..1).map(fields::getJSONObject).single { it.getString("id") == "code" }
            assertEquals(5, code.getInt("max_length"))
            assertEquals(true, code.getString("question").contains("(a+)+$"))
            JSONObject("""{"status":"answered","answers":[{"id":"code","text":"ab"},{"id":"style","selected_ids":["choice-1"]}]}""")
        }
        assertEquals("b", result.getJSONObject("content").getString("style"))
        assertEquals("ab", result.getJSONObject("content").getString("code"))
    }

    @Test fun neverDegradesNestedCredentialRequestsToText() {
        val properties = JSONObject("""{"field":{"anyOf":[{"allOf":[{"title":"password"}]}]}}""")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            form.handle(params(properties), null, null) { _, _ -> error("must not ask") }
        }
        assertEquals("MCP_SECRET_INPUT_REQUIRES_SECURE_FLOW", failure.message)
    }

    @Test fun validatesAllPagesBeforeAsking() {
        val properties = JSONObject()
        repeat(6) { properties.put("field$it", JSONObject()) }
        properties.put("password", JSONObject())
        val failure = assertThrows(IllegalArgumentException::class.java) {
            form.handle(params(properties), null, null) { _, _ -> error("must not ask") }
        }
        assertEquals("MCP_SECRET_INPUT_REQUIRES_SECURE_FLOW", failure.message)
    }

    @Test fun pagesUseTheOriginalIdsAndKeepAllValues() {
        val properties = JSONObject()
        repeat(7) { properties.put("field$it", JSONObject().put("type", "integer")) }
        val pages = mutableListOf<Int>()
        val result = form.handle(params(properties), null, null) { page, request ->
            pages += page
            val questions = request.getJSONArray("questions")
            assertEquals(if (page == 0) 6 else 1, questions.length())
            val answers = JSONArray()
            repeat(questions.length()) { index ->
                val id = questions.getJSONObject(index).getString("id")
                answers.put(JSONObject().put("id", id).put("text", id.removePrefix("field")))
            }
            JSONObject().put("status", "answered").put("answers", answers)
        }
        assertEquals(listOf(0, 1), pages)
        assertEquals("accept", result.getString("action"))
        repeat(7) { assertEquals(it, result.getJSONObject("content").getInt("field$it")) }
    }
}
