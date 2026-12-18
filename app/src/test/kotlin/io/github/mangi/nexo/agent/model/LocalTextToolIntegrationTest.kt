package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTextToolIntegrationTest {
    @Test
    fun `all bundled text engines advertise the emulated tool call stream`() {
        assertTrue(LiteRtLmAgentProvider.capabilities.streamingToolCalls)
        assertTrue(LlamaCppAgentProvider.capabilities.streamingToolCalls)
        assertTrue(MnnAgentProvider.capabilities.streamingToolCalls)
    }

    @Test
    fun `templates never bootstrap an action or become transcript user evidence`() {
        val tools = JSONArray().put(tool("launch_app", "启动应用"))
        val template = JSONObject().put("role", "user").put("content", "打开微信")
            .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER, true)
        val user = AgentConversationCodec.userTextMessage("你好")
        val messages = JSONArray().put(user).put(template)
        assertEquals(null, LocalTextToolProtocol.bootstrapCall(messages, tools))
        assertEquals(listOf("你好"), AgentConversationCodec.transcript(messages, 0).map { it.content })
        val explicit = JSONArray().put(AgentConversationCodec.userTextMessage("打开相机")).put(template)
        val call = LocalTextToolProtocol.bootstrapCall(explicit, tools)
        assertEquals("相机", JSONObject(checkNotNull(call).argumentsJson).getString("app_name"))
        explicit.put(JSONObject().put("role", "tool").put("content", "{}")); explicit.put(template)
        assertEquals(null, LocalTextToolProtocol.bootstrapCall(explicit, tools))
    }

    @Test
    fun `local provider returns a tool-use response for a bootstrapped command`() {
        val tools = JSONArray().put(tool("get_current_context", "读取当前时间"))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "现在几点？"))
        val request = ProviderRequest(
            config = ModelConfig(
                baseUrl = "builtin://litert",
                apiKey = "",
                model = "record",
                systemPrompt = "你是 Nexo。",
                supportsTools = true,
            ),
            messages = messages,
            tools = tools,
        )
        val events = mutableListOf<ProviderEvent>()

        val response = LiteRtLmAgentProvider.complete(request, AgentRunController(), events::add)

        assertEquals(AssistantStopReason.TOOL_USE, response.stopReason)
        assertEquals(
            "get_current_context",
            response.assistantMessage.getJSONArray("tool_calls").getJSONObject(0)
                .getJSONObject("function").getString("name"),
        )
        assertTrue(events.any { it is ProviderEvent.BlockEnd && it.kind == AssistantBlockKind.TOOL_CALL })
        assertTrue(events.any { it is ProviderEvent.Completed && it.reason == "tool_calls" })
    }

    private fun tool(name: String, description: String): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description)
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("query", JSONObject().put("type", "string")),
                        )
                        .put("required", JSONArray().put("query")),
                ),
        )
}
