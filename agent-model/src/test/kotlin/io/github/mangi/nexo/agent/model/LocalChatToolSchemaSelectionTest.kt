package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalChatToolSchemaSelectionTest {
    @Test
    fun selectsOnlyAuthorizedSchemasAndPreservesParameterConstraints() {
        val names = listOf(
            "tool_search", "tool_describe", "tool_activate", "list_directory", "read_file", "write_file",
            "stat_file", "deliver_file", "fetch_url", "named_tool", "preset_tool", "activated", "unrelated_plugin",
        )
        val parameters = JSONObject("""{"type":"object","required":["path"],"properties":{"path":{"type":"string","minLength":2}}}""")
        val authorized = JSONArray(names.map { tool(it, "  detailed   schema  ".repeat(40), parameters) })
        val original = authorized.toString()

        val selected = LocalChatToolSchemaSelection.select(
            authorized = authorized,
            input = "请用 named_tool 生成周报",
            recommended = listOf("preset_tool", "unavailable"),
            active = setOf("activated"),
            selectedSkill = true,
        )
        val selectedNames = (0 until selected.length()).mapTo(mutableSetOf()) {
            selected.getJSONObject(it).getJSONObject("function").getString("name")
        }

        assertEquals(
            setOf(
                "tool_search", "tool_describe", "tool_activate", "list_directory", "read_file", "write_file",
                "stat_file", "deliver_file", "fetch_url", "named_tool", "preset_tool", "activated",
            ),
            selectedNames,
        )
        assertFalse("unavailable" in selectedNames)
        assertFalse("unrelated_plugin" in selectedNames)
        assertEquals(original, authorized.toString())
        val named = (0 until selected.length()).map { selected.getJSONObject(it) }
            .first { it.getJSONObject("function").getString("name") == "named_tool" }
            .getJSONObject("function")
        assertTrue(named.getString("description").length <= 240)
        assertEquals(parameters.toString(), named.getJSONObject("parameters").toString())
    }

    @Test
    fun addsSkillReadOnlyWhenSelectedAndKeepsTheSelectorWithinTheAuthorizedSet() {
        val authorized = JSONArray(listOf(tool("skills_read"), tool("tool_search"), tool("other")))

        val withSkill = LocalChatToolSchemaSelection.select(
            authorized,
            input = "call other",
            recommended = listOf("missing"),
            active = emptySet(),
            selectedSkill = true,
        )
        val withoutSkill = LocalChatToolSchemaSelection.select(
            authorized,
            input = "unrecognized",
            recommended = emptyList(),
            active = emptySet(),
            selectedSkill = false,
        )
        val withSkillNames = (0 until withSkill.length()).map { withSkill.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
        val withoutSkillNames = (0 until withoutSkill.length()).map { withoutSkill.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()

        assertEquals(setOf("skills_read", "other", "tool_search"), withSkillNames)
        assertEquals(setOf("tool_search"), withoutSkillNames)
    }

    private fun tool(name: String, description: String = name, parameters: JSONObject = JSONObject().put("type", "object")) =
        JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", parameters))
}
