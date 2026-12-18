package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRequestProjectorTest {
    private val config = ModelConfig(
        providerId = "fixture-provider",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = "https://fixture.invalid/v1",
        apiKey = "fixture-key",
        model = "fixture-model",
        systemPrompt = "fixture",
    )

    private fun tool(name: String) = AgentToolSchema.function(
        name, "fixture", JSONObject().put("type", "object").put("properties", JSONObject()),
    )

    @Test
    fun requiredPromptMessagesFollowTheSanitizedPublishedToolSet() {
        val required = PromptMessageFactory.system(" tool instructions ", "lookup")
        val user = JSONObject().put("role", "user").put("content", "question")
        val withTool = ModelRequestProjector.forRequest(
            ProviderRequest(config, JSONArray().put(required).put(user), JSONArray().put(tool("lookup"))),
        )
        assertTrue(withTool.messages.toString().contains("tool instructions"))
        assertEquals(1, withTool.tools.length())
        assertFalse(withTool.messages.toString().contains("_nexo_prompt_required_tools"))

        val withoutTool = ModelRequestProjector.forRequest(
            ProviderRequest(config, JSONArray().put(required).put(user), JSONArray()),
        )
        assertFalse(withoutTool.messages.toString().contains("tool instructions"))
        assertEquals(0, withoutTool.tools.length())
        assertTrue(withoutTool.messages.toString().contains("question"))
    }

    @Test
    fun promptProjectionCannotRepublishToolsForFallbackRequests() {
        val request = ModelRequestProjector.forRequest(
            ProviderRequest(
                config,
                JSONArray().put(JSONObject().put("role", "user").put("content", "question")),
                JSONArray().put(tool("lookup")),
                purpose = ProviderRequestPurpose.FALLBACK,
            ),
        )
        assertEquals(0, request.tools.length())
        assertFalse(request.messages.toString().contains("lookup"))
    }
}
