package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRoleRouterTest {
    @Test fun elevenActiveRoutesSurviveLegacySettingsWithRetiredBindings() {
        val pickerKeys = ModelRolePickerTarget.entries.map { it.keyPrefix }
        assertEquals(listOf("auxiliary", "visionFallback", "compaction", "memory", "learning",
            "transcript", "floatingAssistant"), pickerKeys)
        val independentRoles = ModelRole.entries - setOf(ModelRole.VISION_FALLBACK, ModelRole.BACKGROUND_LIGHT)
        val effortKey = ModelRoleSettings.serializer().descriptor.getElementIndex("floatingAssistantEffort")
        assertTrue(effortKey >= 0)
        assertEquals(11, independentRoles.size + pickerKeys.size + 1)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val legacy = """{"notebookModelId":"old","appManagerModelId":"unused","memoryModelId":"m",
            "floatingAssistantModelId":"live","promptOptimizationModelId":"keep"}"""
        val roles = json.decodeFromString(ModelRoleSettings.serializer(), legacy).normalized()
        assertEquals("m", roles.memoryModelId)
        assertEquals("live", roles.floatingAssistantModelId)
        assertEquals("keep", roles.promptOptimizationModelId)
        val saved = json.encodeToString(ModelRoleSettings.serializer(), roles)
        assertFalse("notebook" in saved || "appManager" in saved)
    }


    private val heavyModel = Model(
        id = "heavy",
        modelId = "heavy-pro",
        displayName = "Heavy Pro",
        contextWindowOverride = 128_000,
        toolCall = true,
        attachment = false,
    )
    private val lightModel = Model(
        id = "light",
        modelId = "light-mini",
        displayName = "Light Mini",
        contextWindowOverride = 64_000,
        toolCall = false,
        attachment = false,
    )
    private val compactionModel = Model(
        id = "compact",
        modelId = "compact-fast",
        displayName = "Compact Fast",
        contextWindowOverride = 64_000,
        toolCall = false,
        attachment = false,
    )
    private val visionModel = Model(
        id = "vision",
        modelId = "vision-vl",
        displayName = "Vision VL",
        contextWindowOverride = 128_000,
        toolCall = true,
        attachment = true,
    )
    private val backupVisionModel = Model(
        id = "backup-vision",
        modelId = "backup-vl",
        displayName = "Backup VL",
        contextWindowOverride = 32_000,
        toolCall = true,
        attachment = true,
    )
    private val provider = OpenAiCompatibleProviderSetting(
        id = "p-main",
        name = "Main Cloud",
        baseUrl = "https://main.example.invalid/v1",
        apiKey = "sk-fixture",
        models = listOf(heavyModel, lightModel, compactionModel, visionModel, backupVisionModel),
    )

    @Test
    fun missingCredentialEvidenceCannotActivateAnUnverifiedProvider() {
        val providers = listOf(provider)
        val incomplete = mapOf("another-provider" to true)
        val result = ModelRoleRouter.buildRoutingTable(
            providers = providers,
            candidateSettings = ModelCandidateSettings(
                globalOrder = true, candidates = listOf(ModelCandidateBinding(provider.id, heavyModel.id)),
            ),
            legacySelectedProviderId = provider.id,
            legacySelectedModelId = heavyModel.id,
            credentialReady = incomplete,
        )
        assertNull(result.primaryChat)
        assertFalse(result.fallbackChain.single().eligible)
        assertNull(ModelRoleRouter.findUsableChatModel(providers, heavyModel.id, credentialReady = emptyMap()))
        assertEquals(heavyModel.id, ModelRoleRouter.findUsableChatModel(providers, heavyModel.id)?.modelId)
    }

    @Test
    fun primaryChatPrefersGlobalOrderThenLegacyThenFirstUsable() {
        val fromOrder = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(ModelCandidateBinding("p-main", "light"), ModelCandidateBinding("p-main", "heavy")),
            ),
            legacySelectedProviderId = "p-main",
            legacySelectedModelId = "heavy",
        )
        assertEquals("light", fromOrder.primaryChat?.modelId)
        assertTrue(fromOrder.primaryChat?.fromGlobalOrder == true)

        val fromLegacy = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(globalOrder = true, candidates = emptyList()),
            legacySelectedProviderId = "p-main",
            legacySelectedModelId = "vision",
        )
        assertEquals("vision", fromLegacy.primaryChat?.modelId)

        val fromFirstUsable = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(globalOrder = true, candidates = emptyList()),
            legacySelectedProviderId = "missing",
            legacySelectedModelId = "missing",
        )
        assertEquals("heavy", fromFirstUsable.primaryChat?.modelId)
        assertEquals("first_usable", fromFirstUsable.primaryChat?.source)
    }

    @Test
    fun backgroundLightPrecedenceCoversSubtasksTitleGenAndArchiveClassifier() {
        val roles = ModelRoleSettings(
            auxiliaryProviderId = "p-main",
            auxiliaryModelId = "light",
            compactionProviderId = "p-main",
            compactionModelId = "compact",
            memoryProviderId = "p-main",
            memoryModelId = "vision",
        )
        val table = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(globalOrder = true, candidates = listOf(ModelCandidateBinding("p-main", "heavy"))),
            roleSettings = roles,
        )

        // Default backgroundLight, title generation, and archive classification use auxiliary (not heavy primary).
        assertEquals("light", table.backgroundLight?.modelId)
        assertEquals(
            "light",
            ModelRoleRouter.resolveRoute(
                table, listOf(provider), roles,
                ModelRoleRouteRequest(role = ModelRole.BACKGROUND_LIGHT, backgroundSubtask = BackgroundLightSubtask.TITLE_GENERATION),
                ::buildConfig,
            ).target?.modelId,
        )
        assertEquals(
            "light",
            ModelRoleRouter.resolveRoute(
                table, listOf(provider), roles,
                ModelRoleRouteRequest(role = ModelRole.BACKGROUND_LIGHT, backgroundSubtask = BackgroundLightSubtask.ARCHIVE_CLASSIFICATION),
                ::buildConfig,
            ).target?.modelId,
        )

        // Subtask override > auxiliary > primary.
        assertEquals(
            "compact",
            ModelRoleRouter.resolveRoute(
                table, listOf(provider), roles,
                ModelRoleRouteRequest(role = ModelRole.BACKGROUND_LIGHT, backgroundSubtask = BackgroundLightSubtask.COMPACTION),
                ::buildConfig,
            ).target?.modelId,
        )
        assertEquals(
            "vision",
            ModelRoleRouter.resolveRoute(
                table, listOf(provider), roles,
                ModelRoleRouteRequest(
                    role = ModelRole.BACKGROUND_LIGHT,
                    backgroundSubtask = BackgroundLightSubtask.COMPACTION,
                    scopedCompactionBinding = ModelRoleBinding("vision", "p-main"),
                ),
                ::buildConfig,
            ).target?.modelId,
        )
        assertEquals(
            "vision",
            ModelRoleRouter.resolveRoute(
                table, listOf(provider), roles,
                ModelRoleRouteRequest(role = ModelRole.BACKGROUND_LIGHT, backgroundSubtask = BackgroundLightSubtask.MEMORY),
                ::buildConfig,
            ).target?.modelId,
        )
        // Unset subtask (LEARNING) inherits auxiliary.
        assertEquals(
            "light",
            ModelRoleRouter.resolveRoute(
                table, listOf(provider), roles,
                ModelRoleRouteRequest(role = ModelRole.BACKGROUND_LIGHT, backgroundSubtask = BackgroundLightSubtask.LEARNING),
                ::buildConfig,
            ).target?.modelId,
        )
        // When auxiliary is also unset, falls back cleanly to primaryChat.
        val emptyRoles = ModelRoleSettings()
        val fallbackTable = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(globalOrder = true, candidates = listOf(ModelCandidateBinding("p-main", "heavy"))),
            roleSettings = emptyRoles,
        )
        assertEquals("heavy", fallbackTable.backgroundLight?.modelId)
    }

    @Test
    fun unavailableSpecialistsUseOnlyAnAvailableAuxiliary() {
        val providers = listOf(provider)
        val primary = requireNotNull(ModelRoleRouter.findUsableChatModel(providers, "heavy"))
        val roles = ModelRoleSettings(
            auxiliaryModelId = "light", auxiliaryProviderId = "p-main",
            memoryModelId = "removed", compactionModelId = "removed",
            learningModelId = "removed", transcriptModelId = "removed",
        )
        for (purpose in listOf(BackgroundLightSubtask.MEMORY, BackgroundLightSubtask.COMPACTION,
            BackgroundLightSubtask.LEARNING, BackgroundLightSubtask.TRANSCRIPT)) {
            val selected = ModelRoleRouter.resolveBackgroundLight(providers, roles, primary, purpose)
            assertEquals("light", selected?.modelId)
            assertEquals("auxiliary", selected?.source)
            assertEquals(null, ModelRoleRouter.resolveBackgroundLight(
                providers, roles.copy(auxiliaryModelId = null), primary, purpose,
            ))
            assertEquals(null, ModelRoleRouter.resolveBackgroundLight(
                providers, roles, primary, purpose, credentialReady = mapOf("p-main" to false),
            ))
            assertEquals("heavy", ModelRoleRouter.resolveBackgroundLight(
                providers, ModelRoleSettings(), primary, purpose,
            )?.modelId)
        }
        assertEquals(null, ModelRoleRouter.resolveBackgroundLight(
            providers, ModelRoleSettings(), primary, BackgroundLightSubtask.COMPACTION, ModelRoleBinding("removed"),
        ))
    }

    @Test
    fun backgroundPoolUsesOverrideThenDefaultThenGlobalAndHonorsEmptyOverride() {
        val global = ModelCandidateSettings(globalOrder = true, candidates = listOf(ModelCandidateBinding("p-main", "heavy")))
        val light = ModelCandidateBinding("p-main", "light")
        val vision = ModelCandidateBinding("p-main", "vision")
        val fallback = ModelFallbackSettings(defaultPool = listOf(light), backgroundPool = listOf(
            ModelCandidateBinding("p-main", "removed"), vision,
        ))
        fun select(settings: ModelFallbackSettings) =
            ModelRoleRouter.resolveBackgroundPool(listOf(provider), global, settings)?.modelId
        assertEquals("vision", select(fallback))
        assertEquals("light", select(fallback.copy(backgroundPool = null)))
        assertEquals("heavy", select(fallback.copy(backgroundPool = null, defaultPool = null)))
        assertNull(select(fallback.copy(backgroundPool = emptyList())))
        assertNull(ModelRoleRouter.resolveBackgroundPool(listOf(provider), global, fallback, mapOf("p-main" to false)))
    }

    @Test
    fun visionFallbackPrefersExplicitBindingThenFallbackChainElseRejectsVisionRequired() {
        val rolesWithExplicit = ModelRoleSettings(
            visionFallbackProviderId = "p-main",
            visionFallbackModelId = "vision",
        )
        val tableWithExplicit = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(
                    ModelCandidateBinding("p-main", "heavy"),
                    ModelCandidateBinding("p-main", "backup-vision"),
                ),
            ),
            roleSettings = rolesWithExplicit,
        )
        assertEquals("vision", tableWithExplicit.visionFallback?.modelId)
        assertEquals("vision_explicit", tableWithExplicit.visionFallback?.source)

        val explicitRoute = ModelRoleRouter.resolveRoute(
            table = tableWithExplicit,
            providers = listOf(provider),
            roleSettings = rolesWithExplicit,
            request = ModelRoleRouteRequest(role = ModelRole.PRIMARY_CHAT, requiredVision = true),
            buildConfig = ::buildConfig,
        )
        assertEquals("vision", explicitRoute.target?.modelId)

        // Without explicit visionFallback, routes to first vision model in fallbackChain.
        val tableFromChain = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(
                    ModelCandidateBinding("p-main", "heavy"),
                    ModelCandidateBinding("p-main", "light"),
                    ModelCandidateBinding("p-main", "backup-vision"),
                ),
            ),
            roleSettings = ModelRoleSettings(),
        )
        assertEquals("backup-vision", tableFromChain.visionFallback?.modelId)
        assertEquals("vision_chain", tableFromChain.visionFallback?.source)
        val chainRoute = ModelRoleRouter.resolveRoute(
            table = tableFromChain,
            providers = listOf(provider),
            roleSettings = ModelRoleSettings(),
            request = ModelRoleRouteRequest(role = ModelRole.PRIMARY_CHAT, requiredVision = true),
            buildConfig = ::buildConfig,
        )
        assertEquals("backup-vision", chainRoute.target?.modelId)

        // When no vision model is configured in explicit binding or fallbackChain -> deterministic vision_required rejection.
        val textOnlyTable = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(ModelCandidateBinding("p-main", "heavy"), ModelCandidateBinding("p-main", "light")),
            ),
            roleSettings = ModelRoleSettings(),
        )
        assertNull(textOnlyTable.visionFallback)
        val rejected = ModelRoleRouter.resolveRoute(
            table = textOnlyTable,
            providers = listOf(provider),
            roleSettings = ModelRoleSettings(),
            request = ModelRoleRouteRequest(role = ModelRole.PRIMARY_CHAT, requiredVision = true),
            buildConfig = ::buildConfig,
        )
        assertNull(rejected.target)
        assertEquals("vision_required", rejected.reason)
    }

    @Test
    fun localVoiceProjectsAsrTtsAndPreferredVoiceReadiness() {
        val asrRecord = LocalModelRecord(
            id = "asr-1", displayName = "SenseVoice", fileName = "asr.onnx",
            format = LocalModelFormat.ONNX, sizeBytes = 100L, sha256 = "a",
            inputModalities = listOf("audio"), outputModalities = listOf("text"),
        )
        val ttsRecord = LocalModelRecord(
            id = "tts-1", displayName = "Kokoro", fileName = "tts.litertlm",
            format = LocalModelFormat.LITERT_LM, sizeBytes = 200L, sha256 = "b",
            inputModalities = listOf("text"), outputModalities = listOf("audio"),
        )
        val table = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            roleSettings = ModelRoleSettings(localVoiceModelId = "tts-1"),
            speechSettings = SpeechSettings(
                asr = AsrProvider.LOCAL,
                tts = TtsProvider.LOCAL,
                localAsrModelId = "asr-1",
                localTtsModelId = "tts-1",
            ),
            localModels = listOf(asrRecord, ttsRecord),
        )
        assertTrue(table.localVoice.isReady)
        assertTrue(table.localVoice.asrReady)
        assertTrue(table.localVoice.ttsReady)
        assertEquals("tts-1", table.localVoice.preferredVoiceRecord?.id)
        assertTrue(table.localVoice.summaryLabel.contains("Kokoro"))
        assertTrue(table.localVoice.summaryLabel.contains("SenseVoice"))

        val unconfigured = ModelRoleRouter.buildRoutingTable(providers = listOf(provider))
        assertFalse(unconfigured.localVoice.isReady)
        assertEquals(
            "local_voice_unavailable",
            ModelRoleRouter.resolveRoute(
                unconfigured, listOf(provider), ModelRoleSettings(),
                ModelRoleRouteRequest(role = ModelRole.LOCAL_VOICE), ::buildConfig,
            ).reason,
        )
    }

    @Test
    fun fallbackChainMigratesLegacyFallbackSettingsAndFiltersByCapabilityAndWindow() {
        val migrated = ModelRoleRouter.buildRoutingTable(
            providers = listOf(provider),
            candidateSettings = ModelCandidateSettings(globalOrder = false, enabled = false),
            legacySelectedProviderId = "p-main",
            legacySelectedModelId = "heavy",
            fallbackSettings = ModelFallbackSettings(enabled = true, providerId = "p-main", modelId = "backup-vision"),
        )
        assertEquals(listOf("heavy", "backup-vision"), migrated.fallbackChain.map { it.binding.modelId })

        val filteredToolsAndWindow = ModelRoleRouter.filterFallbackChain(
            table = ModelRoleRouter.buildRoutingTable(
                providers = listOf(provider),
                candidateSettings = ModelCandidateSettings(
                    globalOrder = true,
                    candidates = listOf(
                        ModelCandidateBinding("p-main", "heavy"),
                        ModelCandidateBinding("p-main", "light"), // no tools
                        ModelCandidateBinding("p-main", "backup-vision", minimumContextWindow = 64_000), // 32k < 64k
                        ModelCandidateBinding("p-main", "vision"),
                    ),
                ),
            ),
            exclude = ResolvedModelTarget(provider, heavyModel, source = "primary", fromGlobalOrder = true),
            afterGlobalHead = true,
            request = ModelCandidateRouteRequest(
                purpose = ModelCandidatePurpose.CHAT,
                estimatedInputTokens = 1_000,
                requiredTools = true,
            ),
            buildConfig = ::buildConfig,
        )
        assertEquals(listOf("vision"), filteredToolsAndWindow.map { it.modelId })
    }

    private fun buildConfig(provider: ProviderSetting, model: Model): ModelConfig =
        ModelConfig(
            providerId = provider.id,
            providerName = provider.name,
            baseUrl = provider.baseUrl,
            apiKey = provider.apiKey,
            model = model.modelId,
            modelDisplayName = model.displayName,
            contextWindow = model.effectiveContextWindow,
            systemPrompt = "",
            supportsTools = model.supportsTools,
            supportsImageInput = model.supportsVision,
        )
}
