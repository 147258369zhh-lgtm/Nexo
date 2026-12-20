package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MiniAppModelHostTest {
    private val primary = ModelConfig(
        baseUrl = "https://example.invalid", apiKey = "", model = "text",
        systemPrompt = "original", supportsImageInput = false,
    )

    @Test fun visionUsesEligibleFallbackAndMetersOnlyTheSelectedModel() = runBlocking {
        val image = AgentToolProtocol.ModelImage("data:image/png;base64,AA==", "image/png", 1)
        val vision = primary.copy(model = "vision", supportsImageInput = true)
        val usage = AgentTokenUsage(outputTokens = 2)
        val chunks = mutableListOf<String>()
        val owner = SimpleModelCallControl()
        val provider = object : ModelProvider<SimpleModelCallControl> {
            override val id = "fixture"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, false, true, false, false, false)
            override suspend fun completeSummary(
                request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse = error("not a summary")

            override fun complete(
                request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                assertSame(owner, runController)
                assertEquals("vision", request.config.model)
                assertEquals("system", request.config.systemPrompt)
                assertFalse(request.config.supportsTools)
                assertEquals(0, request.tools.length())
                assertEquals(MiniAppModelImages.MAX_OUTPUT_TOKENS, request.contextOutputTokenCeiling)
                assertEquals(ProviderRequestPurpose.MEMORY_EXTRACTION, request.purpose)
                assertEquals(2, request.messages.getJSONObject(1).getJSONArray("content").length())
                onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.THINKING, 0, "private"))
                onEvent(ProviderEvent.BlockDelta(AssistantBlockKind.TEXT, 1, "answer"))
                onEvent(ProviderEvent.Usage(usage))
                return ProviderResponse(JSONObject().put("finish_reason", "stop").put("content", "fallback"))
            }
        }
        var metered = false
        var routed = false
        val model = MiniAppVisionModelHelper(
            currentConfig = { null },
            fallbackConfig = { primary },
            route = { config, requirements ->
                routed = config === primary && requirements.requiredVision && requirements.estimatedInputTokens == 256
                null
            },
            allProviders = {
                listOf(OpenAiCompatibleProviderSetting("fixture", "provider", primary.baseUrl, apiKey = "fixture",
                    models = listOf(
                        Model("disabled", "off", "off", isEnabled = false, attachment = true),
                        Model("selected", "vision", "on", attachment = true),
                    )))
            },
            selectModel = { if (it == "selected") vision else null },
            restrict = { config, prompt -> config.copy(systemPrompt = prompt, supportsTools = false) },
            newController = { owner },
            provider = { provider },
            recordUsage = { config, recorded, _, success ->
                metered = config.model == "vision" && recorded == usage && success
            },
        )
        val result = model.generate(MiniAppModelGenerateRequest("system", "user", listOf(image), Int.MAX_VALUE)) {
            chunks += it
        }
        assertEquals("answer", result)
        assertEquals(listOf("answer"), chunks)
        assertTrue(routed)
        assertTrue(metered)
    }

    @Test fun providerUpdatesKeepExistingModelsAndRemoveOnlyExistingEntries() = runBlocking {
        val label = Plugin2LocalizedText(mapOf("default" to "Plugin"))
        val active = Plugin2ProviderRef("source", label, label, "openai", primary.baseUrl)
        val models = listOf(Model("key", "model", "model"))
        var current: ProviderSetting? = null
        val operations = mutableListOf<String>()
        val sync = Plugin2ProviderSync(
            find = { current },
            add = { current = it; operations += "add" },
            update = { current = it; operations += "update" },
            remove = { current = null; operations += "remove" },
        )
        sync.synchronize("storage", active)
        assertEquals("storage", current?.id)
        current = (current as OpenAiCompatibleProviderSetting).copy(models = models)
        sync.synchronize("storage", active.copy(baseUrl = primary.baseUrl + "/next"))
        assertEquals(models, current?.models)
        assertEquals(primary.baseUrl + "/next", current?.baseUrl)
        sync.synchronize("storage", null)
        sync.synchronize("storage", null)
        assertEquals(listOf("add", "update", "remove"), operations)
    }
}
