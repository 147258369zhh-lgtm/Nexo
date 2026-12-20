package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RunToolNormalizationTest {
    @Test fun weakPlanArgumentsReachDraftShapeWithoutRelaxingOtherTools() {
        val variants = listOf<Any>(
            JSONArray().put("Inspect").put("Change"),
            "[\"Inspect\",\"Change\"]",
            JSONObject().put("steps", JSONArray().put("Inspect").put("Change")),
            JSONObject().put("steps", "[\"Inspect\",\"Change\"]"),
            "Inspect",
        )
        for (arguments in variants) {
            val message = JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("id", "call")
                .put("function", JSONObject().put("name", "plan_manage").put("arguments", arguments))))
            val parsed = AgentToolProtocol.parseToolCalls(message, preserveInvalidShape = true).single()
            assertFalse(parsed.invalidArgumentShape)
            val normalized = RunToolArguments.normalizeWorkflowToolCall(parsed)
            val draft = JSONObject(normalized.argumentsJson)
            assertEquals("set", draft.getString("action"))
            assertEquals("Inspect", draft.getJSONArray("steps").getJSONObject(0).getString("title"))
            assertEquals("HIGH_RISK", draft.getJSONArray("steps").getJSONObject(0).getString("effect"))
            assertSame(normalized, RunToolArguments.normalizeWorkflowToolCall(normalized))
        }
        val other = JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("function",
            JSONObject().put("name", "write_file").put("arguments", JSONArray().put("unsafe")))))
        assertTrue(AgentToolProtocol.parseToolCalls(other, preserveInvalidShape = true).single().invalidArgumentShape)
    }

    @Test fun generatedQuestionIdsNeverStealAnExplicitId() {
        val call = AgentToolProtocol.ToolCall("1", "request_user_input", """
            {"questions":[{"question":"A"},{"question":"B","id":" q1 "},{"question":"C","id":"q1"}]}
        """.trimIndent())
        val normalized = RunToolArguments.normalizeWorkflowToolCall(call)
        val questions = JSONObject(normalized.argumentsJson).getJSONArray("questions")
        assertEquals(listOf("q2", "q1", "q3"), (0..2).map { questions.getJSONObject(it).getString("id") })
        assertSame(normalized, RunToolArguments.normalizeWorkflowToolCall(normalized))
    }

    @Test fun anExplicitNonAndroidTargetOrInvalidShapeNeverReceivesALocalPath() {
        val call = AgentToolProtocol.ToolCall("1", "stat_file", """{"environment":"ubuntu"}""")
        val invalid = call.copy(argumentsJson = "{}", invalidArgumentShape = true)
        for (request in listOf(call, invalid)) {
            assertSame(request, RunToolArguments.bindExplicitFile(request, listOf("/a")))
        }
    }
}
