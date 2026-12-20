package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DomainToolProjectionTest {
    private val config = ModelConfig(
        providerId = "fixture", providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM, baseUrl = "https://fixture.invalid",
        apiKey = "fixture", model = "model", systemPrompt = "",
    )

    @Test fun wireGroupsOnlyAuthorizedPeersAndKeepsOriginalHistoryAndLateActivations() {
        val schemas = JSONArray()
        AgentDeviceToolCatalog.appendTo(schemas, true, true, false)
        val byId = (0 until schemas.length()).map(schemas::getJSONObject)
            .associateBy { it.getJSONObject("function").getString("name") }
        val tools = JSONArray(listOf("device_status", "network_info", "search_contacts", "search_messages")
            .map(byId::getValue))
        val request = ProviderRequest(config, JSONArray(), tools)
        val projection = DomainToolProjection()
        val wire = projection.project(request)
        assertEquals(listOf("device_info", "personal_search"), wire.request.tools.toolNames().toList())
        assertEquals(4, tools.length())
        val original = wire.request.tools.toString()
        tools.put(byId.getValue("search_audio"))
        val extended = projection.project(request).request.tools
        assertEquals(original.dropLast(1), extended.toString().take(original.length - 1))
        assertEquals("search_audio", extended.getJSONObject(2).getJSONObject("function").getString("name"))
        fun decoded(name: String, action: String): AgentToolProtocol.ToolCall {
            val args = JSONObject().put("action", action).put("query", "abc")
            val function = JSONObject().put("name", name).put("arguments", args.toString())
            val message = JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("function", function)))
            val native = JSONArray().put(JSONObject().put("type", "tool_use").put("name", name))
            AnthropicEphemeralState.attachContentBlocks(message, native)
            val response = wire.decode(ProviderResponse(message))
            assertEquals(name, native.getJSONObject(0).getString("name"))
            return AgentToolProtocol.parseToolCalls(response.assistantMessage).single()
        }
        val allowed = decoded("personal_search", "search_messages")
        assertEquals("search_messages", allowed.name)
        assertEquals("""{"query":"abc"}""", allowed.argumentsJson)
        assertEquals("personal_search", decoded("personal_search", "search_audio").name)
        assertEquals("device_info", decoded("device_info", "search_messages").name)
        assertEquals("network_info", decoded("network_info", "").name)
        assertFalse(projection.project(request.copy(tools = JSONArray().put(byId.getValue("search_contacts"))))
            .request.tools.toString().contains("search_messages"))
    }

    @Test fun mistralHistoryUsesUniquePairedIdsWithoutMutatingOpenAiHistory() {
        val ids = listOf("call_long-openai-id", "n00000000", "中文")
        val calls = JSONArray(ids.map { JSONObject().put("id", it).put("type", "function")
            .put("function", JSONObject().put("name", "read").put("arguments", "{}")) })
        val history = JSONArray().put(JSONObject().put("role", "assistant").put("tool_calls", calls))
        ids.reversed().forEach { history.put(JSONObject().put("role", "tool").put("tool_call_id", it).put("content", it)) }
        val original = history.toString()
        fun request(model: String) = OpenAiChatCompletionsRequest.build(
            OpenAiChatCompletionsRequestOptions(model, false), history, JSONArray(),
        ).getJSONArray("messages")
        val wire = request("mistralai/mistral-small-latest")
        val mapped = (0..2).map { wire.getJSONObject(0).getJSONArray("tool_calls").getJSONObject(it).getString("id") }
        assertEquals(3, mapped.toSet().size)
        assertTrue(mapped.all { it.matches(Regex("[a-zA-Z0-9]{9}")) })
        assertEquals("n00000000", mapped[1])
        mapped.forEachIndexed { i, id -> assertEquals(id, wire.getJSONObject(3 - i).getString("tool_call_id")) }
        assertEquals(wire.toString(), request("codestral-latest").toString())
        assertEquals(ids[0], request("gpt-5").getJSONObject(3).getString("tool_call_id"))
        assertEquals(original, history.toString())
    }
}
