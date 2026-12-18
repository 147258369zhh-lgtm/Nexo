package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.CustomHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentRuntimeRequestConfigResolverTest {
    @Test fun oauthMaintenanceKeepsTheFixedInstructionAndNeverReenablesTools() {
        val local = ModelConfig(providerId = "account", authMode = ProviderAuthModes.OPENAI_CHATGPT,
            baseUrl = "https://fixture.invalid", apiKey = "", model = "fixture", systemPrompt = "chat-system", supportsTools = true)
        val request = RuntimeModelTasks.request(RuntimeModelTaskKind.MEMORY, local, "fixed-extractor", "source data", "source-1")
        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, local)
        assertEquals("fixed-extractor", resolved.config.systemPrompt)
        assertFalse(resolved.config.supportsTools)
        assertFalse(resolved.config.hostedWebSearchEnabled)
        assertEquals("source data", resolved.prompt)
    }
    @Test
    fun onlyNexoProcessesWithSupportedEntryCanDeclareSearchPresentation() {
        val sources = listOf(AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE, "breeno", "xiaoai", "unknown")
        for (source in sources) for (isNexo in listOf(false, true)) {
            val original = request(source, modelConfig("fixture", ReasoningEffort.DEFAULT)
                .copy(supportsSearchSuggestions = true))
            val constrained = AgentRuntimeRequestConfigResolver.constrainPresentation(original, isNexo)
            assertEquals(isNexo && source in sources.take(2), constrained.config.supportsSearchSuggestions)
        }
    }

    @Test
    fun voiceConfigResolutionPreservesOnlyTheEntryPresentationDeclaration() {
        val local = modelConfig("fixture", ReasoningEffort.DEFAULT)
        val original = request(AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
            local.copy(supportsSearchSuggestions = true))
        assertTrue(AgentRuntimeRequestConfigResolver.applyRuntimeConfig(original, local)
            .config.supportsSearchSuggestions)
        assertFalse(AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            original.copy(config = local), local.copy(supportsSearchSuggestions = true),
        ).config.supportsSearchSuggestions)
    }

    @Test
    fun oauthRequestUsesLocalConnectionAndPreservesSupportedTransientChoices() {
        val local = modelConfig("", ReasoningEffort.DEFAULT).copy(
            providerId = "account-provider",
            authMode = ProviderAuthModes.OPENAI_CHATGPT,
            baseUrl = "https://api.openai.com/v1",
            customHeaders = listOf(CustomHeader("x-local", "fixture")),
            reasoningCapabilities = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), canDisable = true,
            ),
        )
        val entry = local.copy(
            apiKey = "fixture-untrusted", baseUrl = "https://untrusted.invalid",
            customHeaders = listOf(CustomHeader("x-untrusted", "fixture")),
            reasoningEffort = ReasoningEffort.HIGH,
            terminalTools = true, deviceSensitiveReadTools = true,
            autoCompactionEnabled = false,
        )
        val request = request("breeno", entry)
        assertTrue(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
        val result = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, local).config

        assertEquals(local.baseUrl, result.baseUrl)
        assertEquals("", result.apiKey)
        assertEquals(local.customHeaders, result.customHeaders)
        assertEquals(ReasoningEffort.HIGH, result.reasoningEffort)
        assertTrue(result.terminalTools)
        assertTrue(result.deviceSensitiveReadTools)
        assertFalse(result.autoCompactionEnabled)
    }

    @Test
    fun oauthRequestCannotChangeLocalAccountOrInjectUnsupportedReasoning() {
        val local = modelConfig("", ReasoningEffort.DEFAULT).copy(
            providerId = "account-provider", authMode = ProviderAuthModes.XAI_GROK,
            reasoningCapabilities = ModelReasoningCapabilities(supportedEfforts = listOf(ReasoningEffort.LOW)),
        )
        val request = request("xiaoai", local.copy(reasoningEffort = ReasoningEffort.MAX))
        assertEquals(ReasoningEffort.LOW,
            AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, local).config.reasoningEffort)
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, local.copy(providerId = "other-provider"))
        }
    }

    @Test
    fun nexoVoiceRequestUsesRuntimeConfigAndUpdatesArchiveMetadata() {
        val runtimeConfig = modelConfig("runtime-key", ReasoningEffort.HIGH)
        val request = request(
            source = AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE,
            config = modelConfig("entry-key", ReasoningEffort.OFF),
        )

        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig)
        val payload = AgentExternalArchivePayload.from(requireNotNull(resolved.handoff).payload)

        assertTrue(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
        assertEquals("runtime-key", resolved.config.apiKey)
        requireNotNull(payload)
        assertTrue(requireNotNull(payload.thinkingEnabled))
        assertEquals(ReasoningEffort.HIGH, payload.reasoningEffort)
    }

    @Test
    fun nexoVoiceRequestKeepsEntryToolSwitchesWhileTakingRuntimeModel() {
        val entry = modelConfig("entry-key", ReasoningEffort.OFF).copy(
            terminalTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            browserTools = false,
        )
        val request = request(source = AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE, config = entry)

        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            request,
            modelConfig("runtime-key", ReasoningEffort.HIGH),
        ).config

        assertEquals("runtime-key", resolved.apiKey)
        assertTrue(resolved.terminalTools)
        assertTrue(resolved.deviceSensitiveReadTools)
        assertTrue(resolved.deviceSensitiveActionTools)
        assertFalse(resolved.browserTools)
    }

    @Test
    fun oemAssistantUsesInstalledConnectionAndKeepsSupportedReasoning() {
        val local = modelConfig("runtime-key", ReasoningEffort.DEFAULT).copy(
            providerId = "configured-provider",
            systemPrompt = "installed-system",
            fromGlobalModelOrder = true,
            customHeaders = listOf(CustomHeader("Authorization", "installed-header")),
            reasoningCapabilities = ModelReasoningCapabilities(
                supportedEfforts = listOf(ReasoningEffort.LOW), canDisable = true,
            ),
        )
        for (source in listOf("breeno", "xiaoai")) {
            val untrusted = request(source, local.copy(
                baseUrl = "https://untrusted.invalid",
                apiKey = "entry-key",
                systemPrompt = "entry-system",
                customHeaders = emptyList(),
                reasoningEffort = ReasoningEffort.OFF,
                supportsSearchSuggestions = true,
                fromGlobalModelOrder = false,
            )).copy(quietProgress = true)
            val request = AgentRuntimeRequestConfigResolver.constrainPresentation(untrusted, isNexoProcess = false)
            assertTrue(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request, isNexoProcess = false))
            val result = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, local, isNexoProcess = false)

            assertEquals(local.baseUrl, result.config.baseUrl)
            assertEquals(local.apiKey, result.config.apiKey)
            assertEquals(local.systemPrompt, result.config.systemPrompt)
            assertEquals(local.customHeaders, result.config.customHeaders)
            assertEquals(ReasoningEffort.OFF, result.config.reasoningEffort)
            assertFalse(result.quietProgress)
            assertFalse(result.config.supportsSearchSuggestions)
            assertTrue(result.config.fromGlobalModelOrder)

            for (mismatch in listOf(local.copy(providerId = "other"), local.copy(model = "other"),
                local.copy(authMode = ProviderAuthModes.XAI_GROK))) {
                assertThrows(IllegalArgumentException::class.java) {
                    AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, mismatch, isNexoProcess = false)
                }
            }
        }
    }

    @Test
    fun a2aRequestUsesRuntimeModelMergesPromptAndConstrainsToolFlags() {
        val runtimeConfig = modelConfig("runtime-key", ReasoningEffort.HIGH).copy(
            systemPrompt = "base-system",
            supportsTools = true,
            supportsSearchSuggestions = true,
            subagentTools = true,
            autoCompactionEnabled = true,
        )
        val entry = ModelConfig(
            baseUrl = "https://nexo-a2a.invalid",
            apiKey = "",
            model = "nexo-a2a-deferred",
            systemPrompt = "a2a-policy-suffix",
            autoCompactionEnabled = true,
            terminalTools = true,
            browserTools = false,
            deviceDirectTools = true,
            deviceSensitiveReadTools = false,
            deviceSensitiveActionTools = true,
            subagentTools = true,
            supportsSearchSuggestions = true,
            supportsTools = true,
        )
        val request = request(source = AgentRuntimeWire.A2A_HANDOFF_SOURCE, config = entry)

        assertTrue(AgentRuntimeRequestConfigResolver.usesDefaultRuntimeConfig(request))
        assertTrue(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig).config
        assertEquals("runtime-key", resolved.apiKey)
        assertEquals("base-system\n\na2a-policy-suffix", resolved.systemPrompt)
        assertTrue(resolved.supportsTools)
        assertFalse(resolved.subagentTools)
        assertFalse(resolved.supportsSearchSuggestions)
        assertTrue(resolved.terminalTools)
        assertFalse(resolved.browserTools)
        assertTrue(resolved.deviceDirectTools)
        assertFalse(resolved.deviceSensitiveReadTools)
        assertTrue(resolved.deviceSensitiveActionTools)

        val noTools = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            request.copy(config = entry.copy(supportsTools = false)),
            runtimeConfig,
        ).config
        assertFalse(noTools.supportsTools)
        val modelWithoutTools = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            request,
            runtimeConfig.copy(supportsTools = false),
        ).config
        assertFalse(modelWithoutTools.supportsTools)
    }

    @Test
    fun localApiKeyRequestKeepsItsEntryConfig() {
        val entryConfig = modelConfig("entry-key", ReasoningEffort.OFF)
        val request = request(source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, config = entryConfig)

        val resolved = AgentRuntimeRequestConfigResolver.applyRuntimeConfig(
            request,
            modelConfig("runtime-key", ReasoningEffort.HIGH),
        )

        assertFalse(AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request))
        assertSame(request, resolved)
        assertSame(entryConfig, resolved.config)
    }

    private fun request(
        source: String,
        config: ModelConfig,
    ): AgentRuntimeWire.RunRequest = AgentRuntimeWire.RunRequest(
        runId = "run-1",
        prompt = "测试",
        config = config,
        images = emptyList(),
        handoff = AgentRuntimeWire.EntryHandoff(
            id = "handoff-1",
            source = source,
            payload = AgentExternalArchivePayload(
                userText = "测试",
                conversationKey = "conversation-1",
                title = "测试",
            ).toJson(),
        ),
    )

    private fun modelConfig(
        apiKey: String,
        reasoningEffort: ReasoningEffort,
    ): ModelConfig = ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = apiKey,
        model = "test-model",
        systemPrompt = "",
        thinkingEnabled = reasoningEffort.enablesReasoning,
        reasoningEffort = reasoningEffort,
    )
}
