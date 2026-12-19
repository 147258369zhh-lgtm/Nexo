package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.context.PersonalSearchTools
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentPersonalSearchToolCatalogTest {
    @Test
    fun schemasUseTheRegisteredNamesExactlyOnce() {
        val tools = JSONArray()
        AgentPersonalSearchToolCatalog.appendTo(tools)
        val names = (0 until tools.length()).map {
            tools.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertEquals(PersonalSearchTools.searches.map { it.name } + listOf("read_personal_item", "summarize_bills"), names)
    }
}
