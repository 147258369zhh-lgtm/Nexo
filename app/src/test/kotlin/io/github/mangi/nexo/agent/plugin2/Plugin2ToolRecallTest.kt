package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.complete
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AgentToolSchema
import io.github.mangi.nexo.agent.model.EndpointKind
import io.github.mangi.nexo.agent.model.ProviderCapabilities
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2ToolRecallTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun disablingPluginAfterSnapshotRemovesItsToolFromFirstModelRequest() = runBlocking {
        val store = Plugin2Store(RuntimeEnvironment.getApplication())
        val settingsStore = Plugin2Store(RuntimeEnvironment.getApplication())
        val id = "fixture.recall"
        store.recordPrivilegedApproval(store.installFromDirectory(Plugin2Scaffold.create(temp.newFolder(), id, "Recall")), granted = true)
        val entry = store.activeTools().single { it.plugin.id == id }
        val name = entry.qualifiedName
        val schemas = JSONArray().put(AgentToolSchema.function(name, "Fixture", entry.schemaJson))
        fun catalog() = NexoLazyToolCatalog(InMemoryCapabilityDirectory(emptyList()),
            toolAllowed = { it == name && Plugin2ToolCatalog.isCurrent(entry, store) },
            discoveryAllowed = { true }, additionalSchemas = schemas)
        val call = JSONObject().put("id", "prior").put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", "{}"))
        val history = listOf(
            ConversationMessage("assistant", toolCallsJson = JSONArray().put(call).toString()),
            ConversationMessage("tool", """{"ok":true}""", toolCallId = "prior"),
            ConversationMessage("assistant", "Done"),
        )
        fun firstRequest(endpoint: EndpointKind): Set<String> {
            val requests = mutableListOf<Set<String>>()
            val provider = object : AgentProviderClient {
                override val id = "fixture"
                override val capabilities = ProviderCapabilities(endpoint, true, true, false, false, false, false)
                override fun complete(request: ProviderRequest, runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                    val tools = request.effectiveTools
                    requests.add((0 until tools.length()).map {
                        tools.getJSONObject(it).getJSONObject("function").getString("name")
                    }.toSet())
                    return ProviderResponse(JSONObject().put("role", "assistant").put("content", "Done").put("finish_reason", "stop"))
                }
            }
            AgentModelClient.complete(ModelConfig(baseUrl = "https://fixture.invalid", apiKey = "fixture",
                model = "fixture", systemPrompt = ""), "Check", AgentToolProtocol.ToolExecutor { error("Unexpected execution") },
                history = history, provider = provider, additionalTools = schemas, lazyToolCatalog = catalog())
            return requests.single()
        }
        val enabled = firstRequest(EndpointKind.CHAT_COMPLETIONS)
        assertTrue(name in enabled)
        assertTrue(name in firstRequest(EndpointKind.ANTHROPIC_MESSAGES))
        settingsStore.setEnabled(id, false)
        assertEquals(enabled - name, firstRequest(EndpointKind.CHAT_COMPLETIONS))
        assertFalse(name in firstRequest(EndpointKind.ANTHROPIC_MESSAGES))
        assertEquals(0, catalog().execute("tool_search", JSONObject().put("query", name))!!.getJSONArray("tools").length())
    }
}
