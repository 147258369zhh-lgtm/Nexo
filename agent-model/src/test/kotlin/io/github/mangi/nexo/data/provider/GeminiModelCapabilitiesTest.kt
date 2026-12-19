package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ReasoningEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiModelCapabilitiesTest {
    @Test
    fun nativeProxyIdentityDoesNotChangeExistingCompatibleConnections() {
        val url = "https://proxy.example/v1beta"
        assertEquals(ProviderSourceTypes.GEMINI,
            ProviderSourceRegistry.resolve(GeminiProviderSetting(id = "proxy", name = "代理", baseUrl = url,
                sourceType = ProviderSourceTypes.CUSTOM)))
        assertEquals(ProviderSourceTypes.CUSTOM,
            ProviderSourceRegistry.resolve(CustomProviderSetting(id = "old", name = "旧兼容连接",
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai")))
    }

    @Test
    fun currentPresetsExposeOnlyDocumentedThinkingLevelsAndCannotDisableThinking() {
        val provider = requireNotNull(BuiltinProviders.providerById(BuiltinProviders.GEMINI_ID))
        assertTrue(provider is GeminiProviderSetting)
        assertFalse(provider.hostedWebSearchEnabled)
        val presets = OfficialModelCatalog.modelsForProvider(provider)
        assertEquals(listOf("gemini-3.8-flash", "gemini-4-argon", "gemini-3.5-flash-lite",
            "gemini-4-neon", "gemini-4-hydrogen", "gemini-4-carbon"), presets.map { it.modelId })
        val additions = OfficialModelCatalog.modelsAddedSince(provider, 6)
        assertEquals(listOf("gemini-4-neon", "gemini-4-hydrogen", "gemini-4-carbon"), additions.map { it.modelId })
        assertEquals(listOf(true, true, false), additions.map { ReasoningEffort.XHIGH in it.reasoningCapabilities!!.supportedEfforts })
        for (model in presets) {
            assertEquals(1_048_576, model.effectiveContextWindow)
            assertTrue(model.supportsVision && model.supportsTools)
            assertTrue(GeminiModelCapabilities.supportsHostedSearch(model.modelId))
            val capabilities = requireNotNull(model.reasoningCapabilities)
            assertTrue(capabilities.mandatory)
            assertFalse(ReasoningEffort.OFF in capabilities.selectableEfforts)
            assertEquals(ReasoningEffort.DEFAULT, capabilities.normalize(ReasoningEffort.OFF))
        }
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            presets.first().reasoningCapabilities!!.supportedEfforts)
        val lite = presets.single { it.modelId == "gemini-3.5-flash-lite" }.reasoningCapabilities!!
        assertEquals(ReasoningEffort.MINIMAL, lite.defaultEffort)
        assertEquals(ReasoningEffort.MINIMAL, lite.supportedEfforts.first())
    }

    @Test
    fun searchCapabilitiesRequireConfirmedModelIdentity() {
        for (id in listOf(
            "gemini-4-argon", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite",
            "gemini-3.1-pro-preview", "gemini-3-flash-preview", "gemini-3-pro-preview",
        )) {
            assertTrue(GeminiModelCapabilities.supportsHostedSearch(" models/$id "))
        }
        for (id in listOf("gemini-4-unknown", "gemini-3.8-flash-tts", "gemini-3.8-live", "gemini-2.5-pro")) {
            assertFalse(GeminiModelCapabilities.supportsHostedSearch(id))
            assertNull(GeminiModelCapabilities.reasoningCapabilities(id))
        }
    }
}
