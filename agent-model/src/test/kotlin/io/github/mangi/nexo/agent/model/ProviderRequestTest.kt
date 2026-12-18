package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProviderRequestTest {
    private val config = ModelConfig(
        providerId = "fixture-provider",
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = "https://provider.invalid/v1",
        apiKey = "fixture-api-key",
        model = "fixture-model",
        systemPrompt = "fixture prompt",
        openAiEndpointMode = OpenAiEndpointMode.RESPONSES,
        hostedWebSearchEnabled = true,
        customHeaders = listOf(CustomHeader("X-Fixture", "header-fixture")),
        extraBodyJson = """{"trace":true}""",
        customBody = listOf(CustomBody("metadata", Json.parseToJsonElement("""{"source":"fixture"}"""))),
    )
    private val chat = ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup")))

    @Test
    fun apiKeyChatPreservesConnectionHeadersBodySearchAndTools() {
        assertEquals(ProviderRequestPurpose.CHAT, chat.purpose)
        assertEquals(ProviderAuthModes.API_KEY, chat.effectiveConfig.authMode)
        assertEquals(config, chat.effectiveConfig)
        assertEquals(1, chat.effectiveTools.length())
    }

    @Test
    fun everyNonChatPurposeKeepsHeadersButRemovesBodyOverridesSearchAndTools() {
        for (purpose in ProviderRequestPurpose.entries) {
            if (purpose == ProviderRequestPurpose.CHAT) continue
            val request = chat.copy(purpose = purpose)
            assertEquals(purpose.name, 0, request.effectiveTools.length())
            assertEquals(
                purpose.name,
                config.copy(hostedWebSearchEnabled = false, extraBodyJson = "", customBody = emptyList()),
                request.effectiveConfig,
            )
        }
    }

    @Test
    fun oauthPinsBothConnectionsAndClearsStaleApiKeysBeforePurposeFiltering() {
        val codex = config.copy(
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
            providerType = ProviderTypes.ANTHROPIC,
            openAiEndpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
        )
        val grok = config.copy(authMode = ProviderAuthModes.XAI_GROK, providerType = ProviderTypes.GEMINI)
        val expectedCodex = config.copy(
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
            providerSourceType = ProviderSourceTypes.OPENAI,
            baseUrl = "https://chatgpt.com/backend-api/codex",
            apiKey = "",
        )
        val expectedGrok = config.copy(
            authMode = ProviderAuthModes.XAI_GROK,
            providerSourceType = ProviderSourceTypes.XAI,
            baseUrl = "https://cli-chat-proxy.grok.com/v1",
            openAiEndpointMode = OpenAiEndpointMode.CHAT_COMPLETIONS,
            apiKey = "",
        )
        for ((input, expected) in listOf(codex to expectedCodex, grok to expectedGrok)) {
            val request = chat.copy(config = input)
            assertEquals(expected, request.effectiveConfig)
            assertEquals(
                expected.copy(hostedWebSearchEnabled = false, extraBodyJson = "", customBody = emptyList()),
                request.copy(purpose = ProviderRequestPurpose.FALLBACK).effectiveConfig,
            )
        }
    }

    @Test
    fun unknownAuthenticationCannotFallBackToApiKey() {
        val unknown = chat.copy(config = config.copy(authMode = "unknown-auth-mode"))
        assertThrows(IllegalStateException::class.java) { unknown.effectiveConfig }
        assertThrows(IllegalStateException::class.java) {
            unknown.copy(purpose = ProviderRequestPurpose.MEMORY_EXTRACTION).effectiveConfig
        }
    }

    @Test
    fun modelWithoutToolSupportOmitsEvenValidChatTools() {
        val request = chat.copy(config = config.copy(supportsTools = false))
        assertEquals(0, request.effectiveTools.length())
        assertEquals(1, request.tools.length())
    }

    @Test
    fun effectiveToolsKeepFirstValidDefinitionInOrderAndIsolateTheSourceCatalog() {
        val source = JSONArray()
            .put(tool("lookup", parameters = JSONObject().put("type", "array")))
            .put(tool("lookup"))
            .put(tool("lookup", description = "duplicate"))
            .put(tool("bad-name!"))
            .put(tool("bad-required", parameters = JSONObject(
                """{"type":"object","properties":{"known":{"type":"string"}},"required":["missing"]}""",
            )))
            .put(JSONObject().put("type", "function"))
            .put(tool("ignored").put("type", "other"))
            .put("invalid")
            .put(tool("second"))
        val request = chat.copy(tools = source)
        val sanitized = request.effectiveTools
        assertEquals(2, sanitized.length())
        val first = sanitized.getJSONObject(0).getJSONObject("function")
        assertEquals("lookup", first.getString("name"))
        assertEquals("first", first.getString("description"))
        assertEquals("object", first.getJSONObject("parameters").getString("type"))
        assertEquals("second", sanitized.getJSONObject(1).getJSONObject("function").getString("name"))

        first.put("description", "changed")
        assertEquals("first", source.getJSONObject(1).getJSONObject("function").getString("description"))
    }

    @Test
    fun localOutputUsesTheSmallerPositiveCeilingAndRejectsInvalidLimits() {
        val budgeted = chat.copy(budgetOutputTokenCeiling = 512)
        assertNull(chat.localOutputTokenCeiling())
        assertEquals(512, budgeted.localOutputTokenCeiling())
        assertEquals(900, chat.copy(contextOutputTokenCeiling = 900).localOutputTokenCeiling())
        assertEquals(512, budgeted.copy(contextOutputTokenCeiling = 900).localOutputTokenCeiling())
        assertEquals(128, budgeted.copy(contextOutputTokenCeiling = 128).localOutputTokenCeiling())
        assertThrows(IllegalArgumentException::class.java) {
            chat.copy(budgetOutputTokenCeiling = 0).localOutputTokenCeiling()
        }
        assertThrows(IllegalArgumentException::class.java) {
            budgeted.copy(contextOutputTokenCeiling = -1).localOutputTokenCeiling()
        }
    }

    @Test
    fun providerCapsOutputByBudgetContextAndAnyLowerBodyLimit() {
        val request = chat.copy(budgetOutputTokenCeiling = 512, contextOutputTokenCeiling = 700)
        assertEquals(512, responsesBody(request).getInt("max_output_tokens"))
        assertEquals(128, responsesBody(request.copy(contextOutputTokenCeiling = 128)).getInt("max_output_tokens"))
        val body = JSONObject().put("model", config.model).put("max_output_tokens", 64)
        ProviderBudgetOutputLimit.apply(body, request, EndpointKind.RESPONSES)
        assertEquals(64, body.getInt("max_output_tokens"))
    }

    @Test
    fun onlyChatGptSkipsTheRemoteContextCapAndStillHonorsTheCostBudget() {
        val codex = chat.copy(
            config = config.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT, apiKey = ""),
            contextOutputTokenCeiling = 128,
        )
        assertNull(codex.providerContextOutputCeiling)
        assertEquals(128, codex.localOutputTokenCeiling())
        assertFalse(responsesBody(codex).has("max_output_tokens"))
        assertEquals(512, responsesBody(codex.copy(budgetOutputTokenCeiling = 512)).getInt("max_output_tokens"))

        val grok = codex.copy(config = codex.config.copy(authMode = ProviderAuthModes.XAI_GROK))
        val body = JSONObject().put("model", config.model)
        ProviderBudgetOutputLimit.apply(body, grok, EndpointKind.CHAT_COMPLETIONS)
        assertEquals(128, body.getInt("max_tokens"))
    }

    private fun responsesBody(request: ProviderRequest) = ProviderBudgetOutputLimit.apply(
        JSONObject().put("model", config.model), request, EndpointKind.RESPONSES,
    )

    private fun tool(
        name: String,
        description: String = "first",
        parameters: JSONObject = JSONObject().put("type", "object").put("properties", JSONObject()),
    ) = AgentToolSchema.function(name, description, parameters)
}
