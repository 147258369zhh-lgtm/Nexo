package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpToolDefinition
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentMcpModuleTest {
    @Test
    fun mcpToolDefinitionAndHeaderExtractionWorkCleanly() {
        val tool = McpToolDefinition(name = "echo", description = "echo input", inputSchemaJson = "{}")
        assertEquals("echo", tool.name)
        val headers = McpToolHeaders.fromSchema(JSONObject().put("type", "object"))
        assertTrue(headers.extract(JSONObject()).isEmpty())
    }
}
