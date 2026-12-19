package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class RunToolNormalizationTest {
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
