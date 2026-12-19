package io.github.mangi.nexo.agent.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MemoryDecisionParsingTest {
    private val source = "以后请用中文回答"

    private fun item() = JSONObject().put("content", source).put("evidence", source)
        .put("topic", "语言").put("scope", "current")

    @Test fun onlyLegacyItemsMayDefaultToAdd() {
        val malformed = JSONArray().put(item()).put(item().put("action", "unknown"))
            .put(item().put("action", "INVALIDATE")).put(item().put("action", "UPDATE").put("targetId", 7))
            .put(item().put("action", "NOOP")).put(item().put("action", "ADD").put("content", JSONObject.NULL))
        val input = JSONObject().put("decisions", malformed).put("items", JSONArray().put(item()))
        assertTrue(MemoryAutomaticExtractor.parseDecisions(input.toString(), source).isEmpty())
        input.remove("decisions")
        assertEquals(MemoryExtractionAction.ADD, MemoryAutomaticExtractor.parseDecisions(input.toString(), source).single().action)
    }

    @Test fun explicitTargetAndFiniteImportanceArePreserved() {
        val decision = item().put("action", "update").put("targetId", " id-one ").put("importance", "NaN")
        val input = JSONObject().put("decisions", JSONArray().put(decision))
        val result = MemoryAutomaticExtractor.parseDecisions(input.toString(), source).single()
        assertEquals(MemoryExtractionAction.UPDATE, result.action)
        assertEquals("id-one", result.targetId)
        assertEquals(0.65, result.importance, 0.0)
    }
}
