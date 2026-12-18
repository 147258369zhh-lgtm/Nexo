package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.ReasoningEffort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelConfigJsonCompatibilityTest {
    private val snapshotJson = Json { encodeDefaults = true }

    @Test
    fun legacyFourFieldPayloadPreservesRuntimeDefaults() {
        val config = Json.decodeFromString<ModelConfig>(legacyPayload)

        assertEquals("", config.providerId)
        assertEquals("", config.providerName)
        assertEquals("openai_compatible", config.providerType)
        assertEquals("", config.providerSourceType)
        assertEquals("", config.modelDisplayName)
        assertNull(config.contextWindow)
        assertEquals("2023-06-01", config.anthropicVersion)
        assertEquals("chat_completions", config.openAiEndpointMode)
        assertEquals("api_key", config.authMode)
        assertEquals("", config.geminiEndpointMode)
        assertFalse(config.hostedWebSearchEnabled)
        assertFalse(config.supportsSearchSuggestions)
        assertTrue(config.supportsTools)
        assertTrue(config.supportsImageInput)
        assertFalse(config.terminalTools)
        assertTrue(config.browserTools)
        assertTrue(config.deviceDirectTools)
        assertFalse(config.deviceSensitiveReadTools)
        assertFalse(config.deviceSensitiveActionTools)
        assertFalse(config.thinkingEnabled)
        assertNull(config.reasoningEffort)
        assertNull(config.reasoningCapabilities)
        assertEquals(ReasoningEffort.OFF, config.effectiveReasoningEffort)
        assertEquals("", config.extraBodyJson)
        assertTrue(config.customHeaders.isEmpty())
        assertTrue(config.customBody.isEmpty())
        assertTrue(config.autoCompactionEnabled)
        assertTrue(config.subagentTools)
        assertFalse(config.fromGlobalModelOrder)
        assertFalse(config.supportsStructuredOutput)
        assertFalse(config.allowInsecureHttp)
        assertEquals(Json.parseToJsonElement(legacyPayload), Json.encodeToJsonElement(config))
    }

    @Test
    fun fullPayloadPreservesExplicitOverridesAndNestedWireValues() {
        val config = Json.decodeFromString<ModelConfig>(fullPayload)

        assertEquals("fixture-provider", config.providerId)
        assertEquals("fixture-model", config.model)
        assertEquals(32768, config.contextWindow)
        assertFalse(config.supportsTools)
        assertFalse(config.supportsImageInput)
        assertFalse(config.autoCompactionEnabled)
        assertFalse(config.subagentTools)
        assertEquals(ReasoningEffort.XHIGH, config.effectiveReasoningEffort)
        assertEquals(ReasoningEffort.LOW, config.reasoningCapabilities?.defaultEffort)
        assertEquals(listOf(CustomHeader("X-Fixture", "dummy-header")), config.customHeaders)
        assertEquals("metadata", config.customBody.single().key)
        assertEquals(
            Json.parseToJsonElement("""{"tag":"dummy-body","weights":[1,2],"enabled":false}"""),
            config.customBody.single().value,
        )
        assertEquals(Json.parseToJsonElement(fullPayload), snapshotJson.encodeToJsonElement(config))
    }

    @Test
    fun hookSnapshotClearsOnlyConnectionAndRequestSecretsAndLeavesOriginalIntact() {
        val original = Json.decodeFromString<ModelConfig>(fullPayload)
        val snapshot = original.forHookSnapshot()

        assertEquals("", snapshot.baseUrl)
        assertEquals("", snapshot.apiKey)
        assertEquals("", snapshot.extraBodyJson)
        assertTrue(snapshot.customHeaders.isEmpty())
        assertTrue(snapshot.customBody.isEmpty())
        val restored = snapshot.copy(
            baseUrl = original.baseUrl,
            apiKey = original.apiKey,
            extraBodyJson = original.extraBodyJson,
            customHeaders = original.customHeaders,
            customBody = original.customBody,
        )
        assertEquals(original, restored)
        assertEquals(Json.parseToJsonElement(fullPayload), snapshotJson.encodeToJsonElement(original))
    }

    private val legacyPayload = """
        {
          "baseUrl": "https://legacy.invalid/v1",
          "apiKey": "dummy-legacy",
          "model": "legacy-model",
          "systemPrompt": "Legacy prompt"
        }
    """.trimIndent()

    private val fullPayload = """
        {
          "providerId": "fixture-provider",
          "providerName": "Fixture provider",
          "providerType": "gemini",
          "providerSourceType": "custom",
          "baseUrl": "https://fixture.invalid/v1",
          "apiKey": "dummy-key",
          "model": "fixture-model",
          "modelDisplayName": "Fixture model",
          "contextWindow": 32768,
          "systemPrompt": "Fixture prompt",
          "anthropicVersion": "2024-01-01",
          "openAiEndpointMode": "responses",
          "hostedWebSearchEnabled": true,
          "supportsSearchSuggestions": true,
          "supportsTools": false,
          "supportsImageInput": false,
          "terminalTools": true,
          "browserTools": false,
          "deviceDirectTools": false,
          "deviceSensitiveReadTools": true,
          "deviceSensitiveActionTools": true,
          "thinkingEnabled": true,
          "reasoningEffort": "xhigh",
          "reasoningCapabilities": {
            "supportedEfforts": ["low", "xhigh"],
            "defaultEffort": "low",
            "defaultEnabled": true,
            "mandatory": false,
            "canDisable": true,
            "supportsBudget": true,
            "maxBudgetTokens": 4096,
            "supportsMaxTokens": false
          },
          "extraBodyJson": "{\"tag\":\"dummy-extra\"}",
          "customHeaders": [{"name":"X-Fixture","value":"dummy-header"}],
          "customBody": [{"key":"metadata","value":{"tag":"dummy-body","weights":[1,2],"enabled":false}}],
          "autoCompactionEnabled": false,
          "subagentTools": false,
          "authMode": "openai_chatgpt",
          "geminiEndpointMode": "vertex_standard",
          "fromGlobalModelOrder": true,
          "supportsStructuredOutput": true,
          "allowInsecureHttp": true
        }
    """.trimIndent()
}
