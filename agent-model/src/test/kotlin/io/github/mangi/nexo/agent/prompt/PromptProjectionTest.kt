package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.AgentModelContextBudgetPolicy
import io.github.mangi.nexo.agent.model.AgentModelFailure
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PromptProjectionTest {
    private fun user(text: String) = JSONObject().put("role", "user").put("content", text)
    private val budget = AgentModelContextBudgetPolicy.forCompaction(2048, 80)
    private val empty = JSONArray()

    @Test fun optionalMemoryCannotDisplacePinnedDataOrRealInput() {
        val messages = JSONArray()
            .put(PromptAssembler.memoryMessage(PromptSource.LONG_TERM, "pin", true))
            .put(PromptAssembler.memoryMessage(PromptSource.PROJECT, "可选".repeat(5000), false))
            .put(user("real"))
            .put(user("note").put(PROMPT_INJECTION_MARKER, true))
        val before = messages.toString()
        val projected = PromptAssembler.assemble(messages, empty, empty, ResolvedPromptInjection(), budget, true, false)
        assertEquals(before, messages.toString())
        assertEquals(listOf("pin", "real", "note"), (0..2).map { projected.messages.getJSONObject(it).getString("content") })
        assertEquals("continuation", projected.assembly.blocks.last().key)
        assertTrue(projected.assembly.blocks.any { it.priority == PromptPriority.OPTIONAL && it.reason.isNotBlank() })
        assertFalse(projected.messages.toString().contains("_nexo_composer"))
    }

    @Test fun nativeProjectionCountsToolInstructionsAndNeverAddsRecommendations() {
        val permitted = JSONArray().put(JSONObject().put("function", JSONObject().put("name", "read")))
        val resolved = ResolvedPromptInjection(recommendedTools = listOf("missing", "read"))
        val failure = assertThrows(AgentModelFailure::class.java) {
            PromptAssembler.assemble(JSONArray().put(user("text")), permitted, permitted, resolved, budget, true, false) { _, tools ->
                assertEquals(permitted.toString(), tools.toString())
                JSONArray().put(user("工具协议".repeat(3000)))
            }
        }
        assertEquals("PROMPT_WINDOW_EXCEEDED", failure.code)
    }
}
