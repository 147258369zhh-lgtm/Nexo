package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolArgumentSanitizerTest {
    @Test
    fun unknownKeyRemovalIsShallowAndIdempotent() {
        val nested = JSONObject().put("keep", 1).put("nested_unknown", true)
        val arguments = JSONObject().put("allowed", nested).put("unknown", "remove")

        assertTrue(AgentToolArgumentSanitizer.stripUnknownKeys(arguments, setOf("allowed")))
        assertEquals(setOf("allowed"), arguments.keys().asSequence().toSet())
        assertTrue(arguments.getJSONObject("allowed").has("nested_unknown"))
        assertFalse(AgentToolArgumentSanitizer.stripUnknownKeys(arguments, setOf("allowed")))
    }

    @Test
    fun nullRemovalRecursesThroughObjectsAndObjectArrayEntries() {
        val arguments = JSONObject()
            .put("root_null", JSONObject.NULL)
            .put("nested", JSONObject().put("nested_null", JSONObject.NULL).put("keep", true))
            .put(
                "rows",
                JSONArray()
                    .put(JSONObject().put("row_null", JSONObject.NULL).put("value", 1))
                    .put(JSONObject().put("value", 2)),
            )

        assertTrue(AgentToolArgumentSanitizer.stripNullFields(arguments))
        assertFalse(arguments.has("root_null"))
        assertFalse(arguments.getJSONObject("nested").has("nested_null"))
        assertEquals(setOf("keep"), arguments.getJSONObject("nested").keys().asSequence().toSet())
        assertFalse(arguments.getJSONArray("rows").getJSONObject(0).has("row_null"))
        assertEquals(1, arguments.getJSONArray("rows").getJSONObject(0).getInt("value"))
        assertFalse(AgentToolArgumentSanitizer.stripNullFields(arguments))
    }
}
