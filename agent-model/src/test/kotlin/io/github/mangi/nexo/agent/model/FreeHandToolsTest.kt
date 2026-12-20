package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FreeHandToolsTest {
    private val strong = ModelConfig(
        baseUrl = "", apiKey = "", model = "gpt-5.4", systemPrompt = "", terminalTools = true,
    )

    @Test fun cliRequiresKnownModelOptInReadyUbuntuAndTerminal() {
        assertTrue(FreeHandTools.cliFirst(strong, true, true))
        assertFalse(FreeHandTools.cliFirst(strong, false, true))
        assertFalse(FreeHandTools.cliFirst(strong, true, false))
        assertFalse(FreeHandTools.cliFirst(strong.copy(terminalTools = false), true, true))
        assertFalse(FreeHandTools.cliFirst(strong.copy(supportsTools = false), true, true))
        for (id in listOf("gpt-5-mini", "gpt-5.4-nano", "custom", "gemini-3-flash")) {
            assertFalse(FreeHandTools.cliFirst(strong.copy(model = id, contextWindow = 1_000_000), true, true))
        }
    }

    @Test fun filteredCatalogPreservesDiscoveryAndActivatedToolsWithoutAddingPermissions() {
        fun schema(id: String) = AgentToolSchema.function(id, "test", JSONObject().put("type", "object"))
        val schemas = NexoToolDiscoveryCatalog.schemas()
            .put(schema("read_file")).put(schema("request_user_input")).put(schema("browser_use"))
        assertSame(schemas, FreeHandTools.select(schemas, emptySet()))
        schemas.put(schema("terminal"))
        val selected = FreeHandTools.select(schemas, setOf("browser_use", "forbidden"))
        assertTrue(FreeHandTools.canPreferCli(selected))
        assertFalse(selected.toString().contains("read_file"))
        assertFalse(selected.toString().contains("forbidden"))
        assertTrue(selected.toString().contains("request_user_input"))
        assertTrue(selected.toString().contains("browser_use"))
        val noDiscovery = JSONArray().put(schema("terminal")).put(schema("read_file"))
        assertSame(noDiscovery, FreeHandTools.select(noDiscovery, emptySet()))
    }

    @Test fun onlySuccessfulCompactionRequestsTriggerFolding() {
        val call = AgentToolProtocol.ToolCall("id", FreeHandTools.COMPACT, "{}")
        val receipt = FreeHandTools.request(strong)
        assertTrue(FreeHandTools.requested(call, receipt))
        assertFalse(FreeHandTools.requested(call.copy(name = "other"), receipt))
        assertFalse(FreeHandTools.requested(call, FreeHandTools.request(strong.copy(model = "unknown"))))
        assertFalse(FreeHandTools.requested(call, AgentToolProtocol.ToolResult("""{"ok":false}""")))
    }
}
