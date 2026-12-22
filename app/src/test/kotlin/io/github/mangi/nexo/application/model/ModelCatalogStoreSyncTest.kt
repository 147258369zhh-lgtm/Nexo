package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.LocalEngineKind
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.Settings
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogStoreSyncTest {

    @Test
    fun remoteSyncAndDiscoveryPropagateAtomicallyToAllConsumersInSameSnapshot() = runBlocking {
        val harness = TestHarness(
            initialProviders = listOf(
                provider("p1", "OpenAI", apiKey = "sk-secret-1", models = listOf(model("m1", "gpt-5", "GPT-5"))),
            ),
            initialOrder = ModelCandidateSettings(globalOrder = true, candidates = listOf(ModelCandidateBinding("p1", "m1"))),
            initialLegacy = Settings(selectedProviderId = "p1", selectedModelId = "m1"),
        )
        try {
            val initial = harness.awaitSnapshot { it.loadState == CatalogLoadState.LOADED }
            assertEquals("m1", initial.primaryChat?.modelId)
            val initialRev = initial.revision

            // Remote sync adds a new model on p1.
            val discoveredModel = model("m2", "gpt-5-mini", "GPT-5 Mini")
            val remoteCatalog = RemoteModelCatalog(
                models = listOf(discoveredModel),
                connection = harness.providers.value.first(),
                accountBinding = null,
            )
            val added = harness.store.addDiscoveredCatalog(remoteCatalog)
            assertEquals(1, added)

            val updated = harness.awaitSnapshot {
                it.revision > initialRev && it.providerById("p1")?.models?.any { m -> m.id == "m2" } == true
            }
            // Settings display, Chat picker, Meeting/Task provider list, and Runtime config all see m2 in the same snapshot.
            assertTrue(updated.displayProviderById("p1")!!.models.any { it.id == "m2" })
            assertTrue(updated.pickerGroups.single().models.any { it.id == "m2" && it.canSelect })
            assertEquals("gpt-5-mini", harness.store.resolveRuntimeConfig("m2")?.model)
            assertEquals("gpt-5", harness.store.resolveRuntimeConfig()?.model)
            assertTrue(harness.writer.remoteSyncCount > 0)
        } finally {
            harness.close()
        }
    }

    @Test
    fun selectionAndOrderDoNotReplayLegacyWritesAfterANewerWriterWins() = runBlocking {
        val harness = TestHarness(initialProviders = listOf(
            provider("p1", "Alpha", models = listOf(model("m1", "alpha-1", "Alpha 1"))),
            provider("p2", "Beta", models = listOf(model("m2", "beta-1", "Beta 1"))),
        ))
        try {
            harness.awaitSnapshot { it.loadState == CatalogLoadState.LOADED }
            harness.writer.afterCommit = {
                harness.legacy.value = Settings(selectedProviderId = "p2", selectedModelId = "m2")
            }
            assertTrue(harness.store.selectPrimary("p1", "m1"))
            assertEquals("m2", harness.legacy.value.selectedModelId)
            assertTrue(harness.store.selectProvider("p1"))
            assertEquals("m2", harness.legacy.value.selectedModelId)
            harness.store.updateFallbackChain(listOf(ModelCandidateBinding("p1", "m1")))
            assertEquals("m2", harness.legacy.value.selectedModelId)
        } finally {
            harness.close()
        }
    }

    @Test
    fun reorderingFallbackChainAtomicallyAlignsPrimaryLegacySelectionAndFiresCallback() = runBlocking {
        val harness = TestHarness(
            initialProviders = listOf(
                provider("p1", "Alpha", apiKey = "key-a", models = listOf(model("m1", "alpha-1", "Alpha 1"))),
                provider("p2", "Beta", apiKey = "key-b", models = listOf(model("m2", "beta-1", "Beta 1"))),
            ),
            initialOrder = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(ModelCandidateBinding("p1", "m1"), ModelCandidateBinding("p2", "m2")),
            ),
            initialLegacy = Settings(selectedProviderId = "p1", selectedModelId = "m1"),
        )
        try {
            val loaded = harness.awaitSnapshot { it.loadState == CatalogLoadState.LOADED }
            assertEquals("p1", loaded.primaryChat?.providerId)
            assertEquals("m1", loaded.primaryChat?.modelId)
            assertTrue(harness.primaryChanges.isEmpty())

            harness.store.updateFallbackChain(
                listOf(ModelCandidateBinding("p2", "m2"), ModelCandidateBinding("p1", "m1")),
            )

            val reordered = harness.awaitSnapshot { it.primaryChat?.providerId == "p2" && it.primaryChat?.modelId == "m2" }
            assertEquals("p2", harness.legacy.value.selectedProviderId)
            assertEquals("m2", harness.legacy.value.selectedModelId)
            assertEquals("m2", reordered.primaryPickerOption()?.id)
            assertEquals("beta-1", harness.store.resolveRuntimeConfig()?.model)

            val change = harness.awaitPrimaryChange(expectedCount = 1).last()
            assertEquals("m1", change.previous?.modelId)
            assertEquals("m2", change.current?.modelId)
            assertFalse(change.isLocalBuiltIn)
            assertTrue(harness.writer.remoteSyncCount >= 1)
        } finally {
            harness.close()
        }
    }

    @Test
    fun disablingOrDeletingActiveProviderOrModelPromotesNextCandidateWithoutStaleIds() = runBlocking {
        val harness = TestHarness(
            initialProviders = listOf(
                provider("p1", "First", apiKey = "key-1", models = listOf(model("m1", "first-1", "First 1"))),
                provider("p2", "Second", apiKey = "key-2", models = listOf(model("m2", "second-1", "Second 1"))),
                provider("p3", "Third", apiKey = "key-3", models = listOf(model("m3", "third-1", "Third 1"))),
            ),
            initialOrder = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(
                    ModelCandidateBinding("p1", "m1"),
                    ModelCandidateBinding("p2", "m2"),
                    ModelCandidateBinding("p3", "m3"),
                ),
            ),
            initialLegacy = Settings(selectedProviderId = "p1", selectedModelId = "m1"),
        )
        try {
            harness.awaitSnapshot { it.primaryChat?.modelId == "m1" }

            // Disabling p1 promotes p2/m2 immediately across every projection.
            harness.providers.value = harness.providers.value.map {
                if (it.id == "p1") (it as OpenAiCompatibleProviderSetting).copy(isEnabled = false) else it
            }
            val afterDisable = harness.awaitSnapshot { it.primaryChat?.modelId == "m2" }
            assertEquals("p2", afterDisable.primaryChat?.providerId)
            assertEquals("second-1", harness.store.resolveRuntimeConfig()?.model)
            assertEquals("m2", afterDisable.primaryPickerOption()?.id)

            // Deleting active model m2 promotes p3/m3 and prunes m2 from fallbackChain & legacy selection.
            harness.store.deleteModel("p2", "m2")
            val afterDeleteModel = harness.awaitSnapshot { it.primaryChat?.modelId == "m3" }
            assertEquals("p3", afterDeleteModel.primaryChat?.providerId)
            assertEquals("p3", harness.legacy.value.selectedProviderId)
            assertEquals("m3", harness.legacy.value.selectedModelId)
            assertFalse(afterDeleteModel.fallbackChain.any { it.binding.modelId == "m2" })
            assertEquals("third-1", harness.store.resolveRuntimeConfig()?.model)

            // Deleting active provider p3 leaves zero stale selected references.
            harness.store.deleteProvider("p3")
            val afterDeleteProvider = harness.awaitSnapshot { it.providerById("p3") == null }
            assertFalse(afterDeleteProvider.fallbackChain.any { it.binding.providerId == "p3" })
            assertEquals(null, afterDeleteProvider.primaryChat)
        } finally {
            harness.close()
        }
    }

    @Test
    fun displayProvidersStripSecretsWhileCredentialReadyRemainsAccurate() = runBlocking {
        val secretProvider = OpenAiCompatibleProviderSetting(
            id = "p-secret",
            name = "Secret Cloud",
            baseUrl = "https://api.example.invalid/v1",
            apiKey = "sk-top-secret-token",
            systemPrompt = "confidential system prompt",
            customHeaders = listOf(CustomHeader("X-Secret", "header-val")),
            customBody = listOf(CustomBody("secretField", JsonPrimitive("body-val"))),
            models = listOf(
                Model(
                    id = "m-sec",
                    modelId = "sec-model",
                    displayName = "Sec Model",
                    customHeaders = listOf(CustomHeader("X-Model-Secret", "model-val")),
                    customBody = listOf(CustomBody("mSecret", JsonPrimitive("m-body"))),
                ),
            ),
        )
        val unconfiguredProvider = OpenAiCompatibleProviderSetting(
            id = "p-blank",
            name = "Unconfigured Cloud",
            baseUrl = "https://blank.example.invalid/v1",
            apiKey = "",
            models = listOf(model("m-blank", "blank-model", "Blank")),
        )
        val harness = TestHarness(
            initialProviders = listOf(secretProvider, unconfiguredProvider),
            initialOrder = ModelCandidateSettings(globalOrder = true, candidates = listOf(ModelCandidateBinding("p-secret", "m-sec"))),
        )
        try {
            val snap = harness.awaitSnapshot { it.loadState == CatalogLoadState.LOADED }
            assertTrue(snap.isCredentialReady("p-secret"))
            assertFalse(snap.isCredentialReady("p-blank"))

            val displayed = requireNotNull(snap.displayProviderById("p-secret"))
            assertEquals("", displayed.apiKey)
            assertEquals(null, displayed.systemPrompt)
            assertTrue(displayed.customHeaders.isEmpty())
            assertTrue(displayed.customBody.isEmpty())
            assertTrue(displayed.models.single().customHeaders.isEmpty())
            assertTrue(displayed.models.single().customBody.isEmpty())

            // Unstripped runtime provider still builds full config with credentials intact.
            val config = harness.store.resolveRuntimeConfig()
            assertNotNull(config)
            assertEquals("sk-top-secret-token", config?.apiKey)
        } finally {
            harness.close()
        }
    }

    @Test
    fun switchingFromLocalBuiltInToCloudEmitsPrimaryChangeWithIsLocalBuiltInFalse() = runBlocking {
        val localProvider = provider(
            id = LocalEngineKind.BUILTIN_LITERT_PROVIDER_ID,
            name = "Built-in LiteRT",
            baseUrl = "http://127.0.0.1:9379/v1",
            apiKey = "",
            models = listOf(model("local-m1", "qwen3-local", "Qwen3 Local")),
        )
        val cloudProvider = provider(
            id = "cloud-openai",
            name = "OpenAI",
            apiKey = "sk-cloud",
            models = listOf(model("cloud-m1", "gpt-5", "GPT-5")),
        )
        val harness = TestHarness(
            initialProviders = listOf(localProvider, cloudProvider),
            initialOrder = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(
                    ModelCandidateBinding(LocalEngineKind.BUILTIN_LITERT_PROVIDER_ID, "local-m1"),
                    ModelCandidateBinding("cloud-openai", "cloud-m1"),
                ),
            ),
        )
        try {
            harness.awaitSnapshot { it.primaryChat?.providerId == LocalEngineKind.BUILTIN_LITERT_PROVIDER_ID }
            harness.store.selectPrimary("cloud-openai", "cloud-m1")
            val next = harness.awaitSnapshot { it.primaryChat?.providerId == "cloud-openai" }
            assertEquals("cloud-m1", next.primaryChat?.modelId)
            val change = harness.awaitPrimaryChange(expectedCount = 1).last()
            assertEquals(LocalEngineKind.BUILTIN_LITERT_PROVIDER_ID, change.previous?.providerId)
            assertEquals("cloud-openai", change.current?.providerId)
            assertFalse(change.isLocalBuiltIn)
        } finally {
            harness.close()
        }
    }

    @Test
    fun conversationWindowOverrideCanRaiseTheConfiguredModelWindowForThatRoute() = runBlocking {
        val smallModel = model("m-small", "small-window", "Small Window").copy(contextWindow = 32_000)
        val harness = TestHarness(
            initialProviders = listOf(provider("p1", "OpenAI", models = listOf(smallModel))),
            initialOrder = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(ModelCandidateBinding("p1", "m-small")),
            ),
        )
        try {
            harness.awaitSnapshot { it.loadState == CatalogLoadState.LOADED }
            val primary = harness.store.resolveRuntimeConfig("m-small")!!
            assertEquals(32_000, primary.knownContextWindow)
            val decision = harness.store.resolveChatRoute(
                primary = primary,
                primaryModelId = "m-small",
                requirements = ModelCandidateRouteRequest(estimatedInputTokens = 700_000),
                pinned = true,
                contextWindowLimit = 1_000_000,
            )
            assertEquals("m-small", decision.selected?.modelId)
            assertEquals(1_000_000, decision.selected?.config?.knownContextWindow)

            val withoutConversationOverride = harness.store.resolveChatRoute(
                primary = primary,
                primaryModelId = "m-small",
                requirements = ModelCandidateRouteRequest(estimatedInputTokens = 1_000),
                pinned = true,
            )
            assertEquals(32_000, withoutConversationOverride.selected?.config?.knownContextWindow)
        } finally {
            harness.close()
        }
    }

    @Test
    fun resolveChatRouteKeepsVisionCapableGlobalHeadAheadOfVisionFallbackAndPreservesSearchCapability() = runBlocking {
        val visionHead = model("m-head", "vision-head", "Vision Head").copy(
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
        )
        val textHead = model("m-text", "text-only", "Text Only").copy(
            inputModalities = listOf(Model.TEXT_MODALITY),
            attachment = false,
        )
        val visionFallback = model("m-vis", "vision-fallback", "Vision Fallback").copy(
            inputModalities = listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY),
        )
        val harness = TestHarness(
            initialProviders = listOf(
                provider("p1", "OpenAI", apiKey = "k1", models = listOf(visionHead, textHead, visionFallback)),
            ),
            initialOrder = ModelCandidateSettings(
                globalOrder = true,
                candidates = listOf(
                    ModelCandidateBinding("p1", "m-head"),
                    ModelCandidateBinding("p1", "m-text"),
                ),
            ),
            initialRoles = ModelRoleSettings(
                visionFallbackProviderId = "p1",
                visionFallbackModelId = "m-vis",
            ),
        )
        try {
            harness.awaitSnapshot { it.loadState == CatalogLoadState.LOADED }
            val primaryWithSearch = harness.store.resolveRuntimeConfig("m-head")!!
                .copy(supportsSearchSuggestions = true)

            // When !pinned and global head already supports vision, global head wins over visionFallback.
            val decision = harness.store.resolveChatRoute(
                primary = primaryWithSearch,
                primaryModelId = "m-head",
                requirements = ModelCandidateRouteRequest(estimatedInputTokens = 100, requiredVision = true),
                pinned = false,
            )
            assertEquals("m-head", decision.selected?.modelId)

            // When pinned primary lacks vision, visionFallback is selected and does NOT inherit primary's supportsSearchSuggestions=true.
            val textPrimaryWithSearch = harness.store.resolveRuntimeConfig("m-text")!!
                .copy(supportsSearchSuggestions = true)
            val fallbackDecision = harness.store.resolveChatRoute(
                primary = textPrimaryWithSearch,
                primaryModelId = "m-text",
                requirements = ModelCandidateRouteRequest(estimatedInputTokens = 100, requiredVision = true),
                pinned = true,
            )
            assertEquals("m-vis", fallbackDecision.selected?.modelId)
            assertEquals(false, fallbackDecision.selected?.config?.supportsSearchSuggestions)

            // NexoModelCatalog delegates resolveChatRoute & resolveFallbackChain through the active store.
            NexoModelCatalog.overrideForTesting(harness.store)
            try {
                val viaCatalog = NexoModelCatalog.resolveChatRoute(
                    primary = primaryWithSearch,
                    primaryModelId = "m-head",
                    requirements = ModelCandidateRouteRequest(estimatedInputTokens = 100, requiredVision = true),
                    pinned = false,
                )
                assertEquals("m-head", viaCatalog.selected?.modelId)
                val chain = NexoModelCatalog.resolveFallbackChain(
                    primary = primaryWithSearch.copy(fromGlobalModelOrder = true),
                    requirements = ModelCandidateRouteRequest(estimatedInputTokens = 100),
                )
                assertEquals(listOf("text-only"), chain.map { it.model })
            } finally {
                NexoModelCatalog.resetForTesting()
            }
        } finally {
            harness.close()
        }
    }

    @Test
    fun earlyCloseUnblocksPendingCatalogLoadWithoutPublishingProviders() = runBlocking {
        val harness = TestHarness(initialProviders = emptyList())
        val store = ModelCatalogStore(
            providersFlow = MutableSharedFlow<List<ProviderSetting>>(),
            candidateSettingsFlow = harness.candidates,
            roleSettingsFlow = harness.roles,
            legacySettingsFlow = harness.legacy,
            writer = harness.writer,
            scope = this,
            configBuilder = { _, _ -> error("Unexpected config") },
        )
        try {
            val pending = async(start = CoroutineStart.UNDISPATCHED) { store.ensureLoaded() }
            assertFalse(pending.isCompleted)
            store.close()
            val failed = withTimeout(2_000) { pending.await() }
            assertEquals(CatalogLoadState.FAILED, failed.loadState)
            assertTrue(failed.providers.isEmpty())
        } finally {
            store.close()
            harness.close()
        }
    }

    @Test
    fun failedCatalogSourceClearsPreviouslyUsableCredentials() = runBlocking {
        val harness = TestHarness(initialProviders = emptyList())
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = ModelCatalogStore(
            providersFlow = kotlinx.coroutines.flow.flow {
                emit(listOf(provider("p1", "Fixture", models = listOf(model("m1", "wire", "Model")))))
                release.await()
                throw java.io.IOException("Storage offline")
            },
            candidateSettingsFlow = harness.candidates,
            roleSettingsFlow = harness.roles,
            legacySettingsFlow = harness.legacy,
            writer = harness.writer,
            scope = this,
            configBuilder = { _, _ -> error("Stale credentials were used") },
        )
        try {
            assertTrue(withTimeout(2_000) { store.ensureLoaded() }.isCredentialReady("p1"))
            release.complete(Unit)
            val failed = withTimeout(2_000) { store.snapshot.first { it.loadState == CatalogLoadState.FAILED } }
            assertFalse(failed.isCredentialReady("p1"))
            assertTrue(failed.providers.isEmpty())
            assertEquals(null, store.resolveRuntimeConfig())
        } finally {
            store.close()
            harness.close()
        }
    }

    @Test
    fun retryRestartsCollectorAfterCatalogSourceFailure() = runBlocking {
        val harness = TestHarness(initialProviders = emptyList())
        var attempts = 0
        val store = ModelCatalogStore(
            providersFlow = kotlinx.coroutines.flow.flow {
                attempts++
                if (attempts == 1) throw java.io.IOException("Temporary storage failure")
                emit(listOf(provider("p1", "Fixture", models = listOf(model("m1", "wire", "Model")))))
            },
            candidateSettingsFlow = harness.candidates,
            roleSettingsFlow = harness.roles,
            legacySettingsFlow = harness.legacy,
            writer = harness.writer,
            scope = this,
            configBuilder = { _, _ -> error("Unexpected config") },
        )
        try {
            val failed = withTimeout(2_000) { store.snapshot.first { it.loadState == CatalogLoadState.FAILED } }
            assertTrue(failed.providers.isEmpty())
            store.retryLoad()
            val loaded = withTimeout(2_000) { store.snapshot.first { it.loadState == CatalogLoadState.LOADED } }
            assertEquals(listOf("p1"), loaded.providers.map { it.id })
            assertEquals(2, attempts)
        } finally {
            store.close()
            harness.close()
        }
    }

    private fun provider(
        id: String,
        name: String,
        baseUrl: String = "https://example.invalid/v1",
        apiKey: String = "fixture-key",
        models: List<Model>,
    ) = OpenAiCompatibleProviderSetting(
        id = id,
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        models = models,
    )

    private fun model(id: String, wireId: String, displayName: String) = Model(
        id = id,
        modelId = wireId,
        displayName = displayName,
        toolCall = true,
    )

    private class TestHarness(
        initialProviders: List<ProviderSetting>,
        initialOrder: ModelCandidateSettings = ModelCandidateSettings(globalOrder = true),
        initialRoles: ModelRoleSettings = ModelRoleSettings(),
        initialLegacy: Settings = Settings(),
    ) {
        val providers = MutableStateFlow(initialProviders)
        val candidates = MutableStateFlow(initialOrder)
        val roles = MutableStateFlow(initialRoles)
        val legacy = MutableStateFlow(initialLegacy)
        val primaryChanges = mutableListOf<PrimaryModelChange>()
        private val primaryChangeCount = MutableStateFlow(0)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val writer = FakeWriter(providers, candidates, roles, legacy)
        val store = ModelCatalogStore(
            providersFlow = providers,
            candidateSettingsFlow = candidates,
            roleSettingsFlow = roles,
            legacySettingsFlow = legacy,
            writer = writer,
            scope = scope,
            configBuilder = { p, m ->
                ModelConfig(
                    providerId = p.id,
                    providerName = p.name,
                    baseUrl = p.baseUrl,
                    apiKey = p.apiKey,
                    model = m.modelId,
                    modelDisplayName = m.displayName,
                    contextWindow = m.effectiveContextWindow,
                    systemPrompt = p.systemPrompt.orEmpty(),
                    supportsTools = m.supportsTools,
                    supportsImageInput = m.supportsVision,
                )
            },
            onPrimaryChanged = { change ->
                primaryChanges += change
                primaryChangeCount.value = primaryChanges.size
            },
        )

        suspend fun awaitSnapshot(predicate: (ModelCatalogSnapshot) -> Boolean): ModelCatalogSnapshot =
            withTimeout(2_000) { store.snapshot.first(predicate) }

        suspend fun awaitPrimaryChange(expectedCount: Int): List<PrimaryModelChange> {
            withTimeout(2_000) { primaryChangeCount.first { it >= expectedCount } }
            return primaryChanges.toList()
        }

        fun close() {
            store.close()
            scope.cancel()
        }
    }

    private class FakeWriter(
        private val providers: MutableStateFlow<List<ProviderSetting>>,
        private val candidates: MutableStateFlow<ModelCandidateSettings>,
        private val roles: MutableStateFlow<ModelRoleSettings>,
        private val legacy: MutableStateFlow<Settings>,
    ) : ModelCatalogWriter {
        var remoteSyncCount = 0

        override suspend fun setGlobalOrder(settings: ModelCandidateSettings) {
            candidates.value = settings.normalized()
            val head = candidates.value.candidates.firstOrNull { it.enabled }
            legacy.value = legacy.value.copy(selectedProviderId = head?.providerId, selectedModelId = head?.modelId)
            afterCommit()
        }

        override suspend fun setLegacySelection(providerId: String?, modelId: String?) {
            legacy.value = legacy.value.copy(selectedProviderId = providerId, selectedModelId = modelId)
        }

        override suspend fun promoteGlobalModel(providerId: String, modelId: String): Boolean {
            val binding = ModelCandidateBinding(providerId, modelId)
            val rest = candidates.value.candidates.filterNot { it.providerId == providerId && it.modelId == modelId }
            candidates.value = ModelCandidateSettings(globalOrder = true, candidates = listOf(binding) + rest).normalized()
            legacy.value = legacy.value.copy(selectedProviderId = providerId, selectedModelId = modelId)
            afterCommit()
            return true
        }

        var afterCommit: () -> Unit = {}

        override suspend fun setRoleSettings(settings: ModelRoleSettings) {
            roles.value = settings.normalized()
        }

        override suspend fun setRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) {
            roles.value = when (keyPrefix) {
                "auxiliary" -> roles.value.copy(auxiliaryProviderId = binding?.providerId, auxiliaryModelId = binding?.modelId)
                "visionFallback" -> roles.value.copy(visionFallbackProviderId = binding?.providerId, visionFallbackModelId = binding?.modelId)
                else -> roles.value
            }.normalized()
        }

        override suspend fun setFloatingAssistantEffort(effort: ReasoningEffort?) {
            roles.value = roles.value.copy(floatingAssistantEffort = effort?.wireValue).normalized()
        }

        override suspend fun setLocalVoiceModelId(recordId: String?) {
            roles.value = roles.value.copy(localVoiceModelId = recordId).normalized()
        }

        override suspend fun syncRemoteCatalog(catalog: RemoteModelCatalog, adoptedModelIds: Set<String>): RemoteModelSyncResult {
            val additions = catalog.models.filter { it.modelId in adoptedModelIds }
            providers.value = providers.value.map { p ->
                if (p.id != catalog.connection.id) p
                else (p as OpenAiCompatibleProviderSetting).copy(models = p.models + additions)
            }
            return RemoteModelSyncResult(applied = additions.isNotEmpty(), fetchedCount = catalog.models.size, addedCount = additions.size)
        }

        override suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int {
            providers.value = providers.value.map { p ->
                if (p.id != catalog.connection.id) p
                else (p as OpenAiCompatibleProviderSetting).copy(models = p.models + catalog.models)
            }
            return catalog.models.size
        }

        override suspend fun deleteProvider(providerId: String) {
            providers.value = providers.value.filterNot { it.id == providerId }
        }

        override suspend fun resetBuiltIn(providerId: String) = Unit

        override suspend fun deleteModel(providerId: String, modelId: String) {
            deleteModels(providerId, setOf(modelId))
        }

        override suspend fun deleteModels(providerId: String, modelIds: Set<String>) {
            providers.value = providers.value.map { p ->
                if (p.id != providerId) p
                else (p as OpenAiCompatibleProviderSetting).copy(models = p.models.filterNot { it.id in modelIds })
            }
        }

        override suspend fun repairSelection(): Settings {
            val firstProvider = providers.value.firstOrNull { it.isEnabled }
            val firstModel = firstProvider?.models?.firstOrNull { it.isEnabled }
            val repaired = legacy.value.copy(selectedProviderId = firstProvider?.id, selectedModelId = firstModel?.id)
            legacy.value = repaired
            return repaired
        }

        override suspend fun syncRemotePreferences() {
            remoteSyncCount++
        }
    }
}
