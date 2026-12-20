package io.github.mangi.nexo.ui.model

import io.github.mangi.nexo.application.model.modelHealthLabel
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.CatalogCapability
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.enabledModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AgentModelPickerProjectorTest {
    @Test
    fun project_excludesDisabledProvidersAndModelsStrictly() {
        val selected = model(id = "model-selected", displayName = "GPT 5.6", contextWindowOverride = 1_050_000)
        val providers = listOf(
            provider(
                id = "disabled-provider",
                name = "Disabled",
                enabled = false,
                models = listOf(model(id = "hidden-provider-model")),
            ),
            provider(
                id = "no-enabled-models",
                name = "No enabled models",
                models = listOf(model(id = "disabled-only-model", enabled = false)),
            ),
            provider(
                id = "openai",
                name = "OpenAI",
                sourceType = ProviderSourceTypes.OPENAI,
                models = listOf(
                    model(id = "disabled-model", enabled = false),
                    selected,
                ),
            ),
        )

        val result = AgentModelPickerProjector.project(
            providers = providers,
            selectedProviderId = "openai",
            selectedModelId = selected.id,
        )

        val models = result.providerGroups.flatMap { it.models }
        assertEquals(listOf("openai"), result.providerGroups.map { it.providerId })
        assertEquals(listOf(selected.id), models.map { it.id })
        assertEquals(selected.id, result.selectedModel?.id)
        assertEquals(1_050_000, result.selectedModel?.contextWindow)
    }

    @Test
    fun project_usesAnAvailableModelWhenStoredSelectionLacksCredentials() {
        val selected = model(id = "selected", displayName = "Selected")
        val result = AgentModelPickerProjector.project(
            providers = listOf(
                provider(
                    id = "missing-key",
                    apiKey = "   ",
                    models = listOf(selected),
                ),
                provider(
                    id = "configured",
                    models = listOf(model(id = "available")),
                ),
            ),
            selectedProviderId = "missing-key",
            selectedModelId = selected.id,
        )

        assertEquals(listOf("configured"), result.providerGroups.map { it.providerId })
        assertEquals("available", result.selectedModel?.id)
        assertEquals("configured", result.selectedModel?.providerId)
    }

    @Test
    fun project_showsKeylessLocalProvider() {
        val local = model(id = "gemma-local")
        val result = AgentModelPickerProjector.project(
            providers = listOf(
                provider(
                    id = "ollama",
                    baseUrl = "http://127.0.0.1:11434/v1",
                    apiKey = "",
                    models = listOf(local),
                ),
            ),
            selectedProviderId = "ollama",
            selectedModelId = local.id,
        )

        assertEquals(listOf("ollama"), result.providerGroups.map { it.providerId })
        assertEquals(local.id, result.selectedModel?.id)
    }

    @Test
    fun project_showsBothOAuthProvidersWithoutApiKeys() {
        val providers = listOf(
            provider(
                id = "chatgpt",
                apiKey = "",
                authMode = ProviderAuthModes.OPENAI_CHATGPT,
                models = listOf(model("chatgpt-model")),
            ),
            provider(
                id = "grok",
                apiKey = "",
                authMode = ProviderAuthModes.XAI_GROK,
                models = listOf(model("grok-model")),
            ),
        )

        val result = AgentModelPickerProjector.project(providers, "grok", "grok-model")

        assertEquals(listOf("chatgpt", "grok"), result.providerGroups.map { it.providerId })
        assertEquals(listOf("chatgpt-model", "grok-model"), result.providerGroups.flatMap { it.models }.map { it.id })
        assertEquals("grok-model", result.selectedModel?.id)
    }

    @Test
    fun project_doesNotTreatUnknownAuthModesAsConfiguredApiKeys() {
        val result = AgentModelPickerProjector.project(
            providers = listOf(provider("unknown", authMode = "unsupported", models = listOf(model("model")))),
            selectedProviderId = null,
            selectedModelId = null,
        )

        assertEquals(emptyList<AgentModelProviderGroupUi>(), result.providerGroups)
        assertNull(result.selectedModel)
    }

    @Test
    fun project_selectsFirstConfiguredModelWhenNoSelectionWasPersisted() {
        val result = AgentModelPickerProjector.project(
            providers = listOf(
                provider(
                    id = "unconfigured",
                    apiKey = "",
                    models = listOf(model("hidden")),
                ),
                provider(
                    id = "configured",
                    models = listOf(model("available")),
                ),
            ),
            selectedProviderId = null,
            selectedModelId = null,
        )

        assertEquals("available", result.selectedModel?.id)
        assertEquals("configured", result.selectedModel?.providerId)
    }

    @Test
    fun filterGroups_matchesModelNamesIdsAndProviderNames() {
        fun option(id: String, providerId: String, providerName: String, displayName: String) =
            AgentModelOptionUi(
                id = id,
                providerId = providerId,
                providerName = providerName,
                providerSourceType = ProviderSourceTypes.CUSTOM,
                modelId = id,
                displayName = displayName,
                contextWindow = null,
            )
        val state = AgentModelPickerUiState(
            providerGroups = listOf(
                AgentModelProviderGroupUi(
                    providerId = "deepseek",
                    providerName = "DeepSeek",
                    providerSourceType = ProviderSourceTypes.CUSTOM,
                    models = listOf(
                        option("deepseek-v4.1-flash", "deepseek", "DeepSeek", "DeepSeek V4.1 Flash"),
                        option("deepseek-r2", "deepseek", "DeepSeek", "DeepSeek R2"),
                    ),
                ),
                AgentModelProviderGroupUi(
                    providerId = "zhipu",
                    providerName = "智谱",
                    providerSourceType = ProviderSourceTypes.CUSTOM,
                    models = listOf(option("glm-5", "zhipu", "智谱", "GLM-5")),
                ),
            ),
        )

        assertEquals(state.providerGroups, state.filterGroups("  "))
        assertEquals(
            listOf("deepseek-v4.1-flash"),
            state.filterGroups("v4flash").flatMap { it.models }.map { it.id },
        )
        assertEquals(listOf("glm-5"), state.filterGroups("智谱").flatMap { it.models }.map { it.id })
        assertEquals(
            listOf("deepseek-r2"),
            state.filterGroups("deepseek r2").flatMap { it.models }.map { it.id },
        )
        assertEquals(emptyList<AgentModelProviderGroupUi>(), state.filterGroups("claude"))
        assertEquals(3, state.modelCount)
    }

    @Test
    fun latestContextUsage_usesLastMeasuredRoundAndSelectedWindow() {
        val selected = AgentModelOptionUi(
            id = "model",
            providerId = "provider",
            providerName = "Provider",
            providerSourceType = ProviderSourceTypes.CUSTOM,
            modelId = "model",
            displayName = "Model",
            contextWindow = 100_000,
        )
        val messages = listOf(
            AgentMessageUi(id = "first", content = "one", usage = TokenUsageUi(contextTokens = 10_000)),
            AgentMessageUi(id = "missing", content = "two"),
            AgentMessageUi(id = "last", content = "three", usage = TokenUsageUi(contextTokens = 82_000)),
        )

        val usage = latestContextUsage(messages, selected)

        assertEquals(82_000, usage.contextTokens)
        assertEquals(100_000, usage.contextWindow)
        assertEquals(0.82f, usage.progress ?: 0f, 0.0001f)
        assertEquals("82K / 100K tokens · 82.0%", formatContextUsage(usage))
    }

    @Test
    fun contextUsageProgress_handlesMissingInvalidAndOverflowValues() {
        assertNull(contextUsageProgress(null, 100_000))
        assertNull(contextUsageProgress(10_000, null))
        assertNull(contextUsageProgress(10_000, 0))
        assertEquals(0f, contextUsageProgress(0, 100_000) ?: -1f, 0f)
        assertEquals(1f, contextUsageProgress(120_000, 100_000) ?: -1f, 0f)
        assertEquals("1.05M", formatCompactTokenCount(1_050_000))
        assertEquals(
            "No usage data yet",
            formatContextUsage(AgentContextUsageUi(contextTokens = null, contextWindow = 100_000)),
        )
        assertEquals(
            "Context window unknown, so automatic compaction is off",
            formatContextUsage(AgentContextUsageUi(contextTokens = 12_000, contextWindow = null)),
        )
    }

    @Test
    fun contextUsageFormattingUsesTheRequestedLocale() {
        assertEquals(
            "82K / 100K tokens · 82,0%",
            formatContextUsage(
                usage = AgentContextUsageUi(contextTokens = 82_000, contextWindow = 100_000),
                locale = java.util.Locale.GERMANY,
            ),
        )
    }

    @Test
    fun enabledModel_requiresBothProviderAndModelEnabled() {
        val providers = listOf(
            provider(id = "off", enabled = false, models = listOf(model(id = "in-disabled-provider"))),
            provider(id = "on", models = listOf(model(id = "available"), model(id = "disabled", enabled = false))),
        )

        assertEquals("on", providers.enabledModel("available")?.provider?.id)
        assertNull(providers.enabledModel("disabled"))
        assertNull(providers.enabledModel("in-disabled-provider"))
        assertNull(providers.enabledModel("deleted"))
        assertNull(providers.enabledModel(null))
    }

    @Test
    fun enabledModel_requiresUsableTransportCredentials() {
        val providers = listOf(
            provider(id = "missing-key", apiKey = "", models = listOf(model(id = "api-model"))),
            provider(id = "local", apiKey = "", baseUrl = "http://127.0.0.1:8080/v1", models = listOf(model(id = "local-model"))),
            provider(id = "oauth", apiKey = "", authMode = ProviderAuthModes.OPENAI_CHATGPT, models = listOf(model(id = "oauth-model"))),
        )

        assertNull(providers.enabledModel("api-model"))
        assertEquals("local", providers.enabledModel("local-model")?.provider?.id)
        assertEquals("oauth", providers.enabledModel("oauth-model")?.provider?.id)
    }

    @Test
    fun enabledModel_can_disambiguate_a_model_id_by_provider() {
        val providers = listOf(
            provider(id = "first", models = listOf(model(id = "shared"))),
            provider(id = "second", models = listOf(model(id = "shared"))),
        )

        assertEquals("first", providers.enabledModel("shared")?.provider?.id)
        assertEquals("second", providers.enabledModel("shared", "second")?.provider?.id)
        assertNull(providers.enabledModel("shared", "missing"))
    }

    @Test
    fun staleImageBindingFallsBackToChatEvenWhenTheImageModelIsMarkedAsText() {
        val image = model("old-image-binding", "gpt-image-2.6-sunburst").copy(outputModalities = listOf("text"))
        val chat = model("ready-chat", "gemini-image-and-text").copy(outputModalities = listOf("text", "image"))
        val providers = listOf(provider("image-route", models = listOf(image)), provider("chat-route", models = listOf(chat)))

        assertNull(providers.enabledModel(image.id))
        val picker = AgentModelPickerProjector.project(providers, "image-route", image.id)
        val options = picker.providerGroups.flatMap { it.models }
        assertEquals(listOf(chat.id), options.map { it.id })
        assertEquals(chat.id, picker.selectedModel?.id)
    }

    @Test
    fun catalogSeparatesCapabilityAndHealthAndNeverTreatsSpeechAsChat() {
        val asr = model("whisper").copy(inputModalities = listOf("audio"))
        val tts = model("synth").copy(outputModalities = listOf("audio"))
        val chat = model("chat").copy(inputModalities = listOf("text", "image"), toolCall = true)
        val providers = listOf(provider("remote", models = listOf(asr, tts, chat)))
        val verified = ModelHealthRecord("chat", verified = true, checkedAt = 100L, message = "passed")
        val health = mapOf(ModelHealthKey("remote", chat.id) to verified,
            ModelHealthKey("remote", asr.id) to verified) // Different wire ID: ignore the old result.
        val state = AgentModelPickerProjector.project(providers, "remote", asr.id, health)
        val options = state.providerGroups.single().models.associateBy { it.id }

        assertEquals(setOf(chat.id), options.keys)
        assertEquals(chat.id, state.selectedModel?.id)
        assertEquals(listOf(CatalogCapability.TEXT, CatalogCapability.TOOLS, CatalogCapability.VISION), state.selectedModel?.capabilities)
        assertEquals(verified, state.selectedModel?.health)
        assertEquals("基础文本已验证", modelHealthLabel(verified, now = 1_000L))
        assertEquals("曾验证文本 · 已过期", modelHealthLabel(verified, now = 90_000_000L))
    }

    private fun provider(
        id: String,
        name: String = id,
        sourceType: String = ProviderSourceTypes.CUSTOM,
        enabled: Boolean = true,
        apiKey: String = "test-key",
        authMode: String = ProviderAuthModes.API_KEY,
        baseUrl: String = "https://example.com/$id",
        models: List<Model>,
    ) = CustomProviderSetting(
        id = id,
        name = name,
        baseUrl = baseUrl,
        sourceType = sourceType,
        apiKey = apiKey,
        authMode = authMode,
        isEnabled = enabled,
        models = models,
    )

    private fun model(
        id: String,
        modelId: String = id,
        displayName: String = modelId,
        enabled: Boolean = true,
        contextWindowOverride: Int? = null,
    ) = Model(
        id = id,
        modelId = modelId,
        displayName = displayName,
        isEnabled = enabled,
        contextWindowOverride = contextWindowOverride,
    )
}
