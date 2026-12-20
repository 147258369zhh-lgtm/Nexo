package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.control.ControlAuthorization
import io.github.mangi.nexo.agent.control.ControlModelCatalog
import io.github.mangi.nexo.agent.control.CurrentModelControlProvider
import io.github.mangi.nexo.agent.control.ModelCatalogControlProvider
import io.github.mangi.nexo.agent.control.NexoAppControlAuditStore
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.SettingsControlOrigin
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.mangi.nexo.agent.control.NexoControlRegistry
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import org.json.JSONObject
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.migrateGlobalModelOrder
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.SubagentConfigSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelCandidateRoutingTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        runBlocking {
            ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
                id = PRIMARY_PROVIDER,
                name = "Primary",
                baseUrl = "https://primary.example.invalid/v1",
                apiKey = "fixture",
                models = listOf(Model(
                    id = PRIMARY_MODEL,
                    modelId = "primary-api",
                    displayName = "Primary",
                )),
            ))
            ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
                id = ROUTE_PROVIDER,
                name = "Route",
                baseUrl = "https://route.example.invalid/v1",
                apiKey = "fixture",
                models = listOf(Model(
                    id = ROUTE_MODEL,
                    modelId = "route-vision-api",
                    displayName = "Route Vision",
                    contextWindowOverride = 100_000,
                    attachment = true,
                    toolCall = true,
                )),
            ))
        }
    }

    @Test
    fun catalogPersistsFirstUsableSelectionAndOrderInOneRevisionAndRejectsStaleWrites() = runBlocking {
        val initial = SettingsDataStore.modelOrderSnapshot()
        val requested = listOf(ModelCandidateBinding("missing", "unknown"), ModelCandidateBinding(ROUTE_PROVIDER, ROUTE_MODEL))
        RuntimeConfigRepository.setModelCandidateSettings(ModelCandidateSettings(candidates = requested))
        val written = SettingsDataStore.modelOrderSnapshot()
        assertEquals(initial.revision + 1L, written.revision)
        assertEquals(requested.map { it.modelId }, written.order.candidates.map { it.modelId })
        assertEquals(ROUTE_PROVIDER, written.selectedProviderId)
        assertEquals(ROUTE_MODEL, written.selectedModelId)
        assertEquals(ROUTE_MODEL, SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
        SettingsDataStore.setSelection(PRIMARY_PROVIDER, PRIMARY_MODEL)
        val intervening = SettingsDataStore.modelOrderSnapshot()
        assertNull(SettingsDataStore.commitModelOrder(
            written, initial.order, initial.selectedProviderId, initial.selectedModelId,
        ))
        assertEquals(intervening, SettingsDataStore.modelOrderSnapshot())
    }

    @Test
    fun undoCurrentModelRestoresSelectionAndRejectsAnInterveningSelectionOnlyChange() = runBlocking {
        val first = ModelCandidateBinding(PRIMARY_PROVIDER, PRIMARY_MODEL)
        val second = ModelCandidateBinding(ROUTE_PROVIDER, ROUTE_MODEL)
        RuntimeConfigRepository.setModelCandidateSettings(ModelCandidateSettings(candidates = listOf(first, second)))
        val plane = NexoSettingsControlPlane.get(context)
        suspend fun selectRoute() = plane.applyJson(
            "settings.current_model", JSONObject().put("providerId", ROUTE_PROVIDER).put("modelId", ROUTE_MODEL),
            SettingsActorKind.LOCAL_USER,
        ).getString("auditId")
        SettingsDataStore.clearSelectedModelIdForProvider(ROUTE_PROVIDER)
        val receipt = selectRoute()
        assertEquals(ROUTE_MODEL, SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
        assertEquals(ROUTE_MODEL, SettingsDataStore.settings().selectedModelId)
        plane.rollbackJson(receipt, SettingsActorKind.LOCAL_USER)
        assertEquals(PRIMARY_MODEL, SettingsDataStore.settings().selectedModelId)
        assertEquals(PRIMARY_MODEL, SettingsDataStore.modelCandidateSettings().candidates.first().modelId)
        assertNull(SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
        val secondReceipt = selectRoute()
        SettingsDataStore.setSelection(PRIMARY_PROVIDER, PRIMARY_MODEL)
        val newer = SettingsDataStore.modelOrderSnapshot()
        assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", runCatching {
            plane.rollbackJson(secondReceipt, SettingsActorKind.LOCAL_USER)
        }.exceptionOrNull()?.message)
        assertEquals(newer, SettingsDataStore.modelOrderSnapshot())
    }

    @Test
    fun undoGlobalOrderRestoresPriorProviderMemoryAndRejectsClearedKeys() = runBlocking {
        SettingsDataStore.setSelection(ROUTE_PROVIDER, "previous-route")
        SettingsDataStore.setSelection(PRIMARY_PROVIDER, PRIMARY_MODEL)
        val plane = NexoSettingsControlPlane.get(context)
        suspend fun changeOrder() = plane.applyJson(
            "settings.model_candidates", JSONObject().put("candidates", org.json.JSONArray().put(
                JSONObject().put("providerId", ROUTE_PROVIDER).put("modelId", ROUTE_MODEL),
            )), SettingsActorKind.LOCAL_USER,
        ).getString("auditId")
        val receipt = changeOrder()
        assertEquals(ROUTE_MODEL, SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
        plane.rollbackJson(receipt, SettingsActorKind.LOCAL_USER)
        assertEquals("previous-route", SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
        val newer = changeOrder()
        SettingsDataStore.clearSelectedModelIdForProvider(ROUTE_PROVIDER)
        assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", runCatching {
            plane.rollbackJson(newer, SettingsActorKind.LOCAL_USER)
        }.exceptionOrNull()?.message)
        assertNull(SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
    }

    @Test
    fun modelWritesUseOriginalRevisionEvenWhenPendingIsFollowedByAnIdenticalRepair() = runBlocking {
        val catalog = ControlModelCatalog(
            ensureBuiltInsMerged = {}, allProviders = ProviderRepository::allProviders,
            providerByModelId = ProviderRepository::providerByModelId, providerById = ProviderRepository::providerById,
            currentRuntimeConfig = { error("unexpected read after commit") }, primaryRuntimeConfig = { null },
            credentialReady = { true }, configFor = RuntimeConfigRepository::buildRuntimeConfig,
        )
        val target = JSONObject().put("providerId", ROUTE_PROVIDER).put("modelId", ROUTE_MODEL)
        for ((key, args) in listOf(
            "settings.current_model" to target,
            "settings.model_candidates" to JSONObject().put("candidates", org.json.JSONArray().put(target)),
        )) {
            SettingsDataStore.setSelection(PRIMARY_PROVIDER, PRIMARY_MODEL)
            val initial = SettingsDataStore.modelOrderSnapshot()
            var checks = 0
            val auth = object : ControlAuthorization {
                override fun hasActiveController() = false
                override suspend fun authorizeAppControl(
                    context: android.content.Context, info: NexoControlCapabilityInfo, parameters: JSONObject,
                    permissionMode: AgentPermissionMode, settingsOrigin: SettingsControlOrigin?, isUndo: Boolean,
                ) = true
                override suspend fun effectiveMode(): AgentPermissionMode {
                    if (++checks == 2) {
                        val pending = NexoAppControlAuditStore(context).list(1).single()
                        assertEquals("PENDING", pending.getString("phase"))
                        assertEquals(key, pending.getString("capabilityId"))
                        SettingsDataStore.setSelection(PRIMARY_PROVIDER, PRIMARY_MODEL)
                    }
                    return AgentPermissionMode.SMART_APPROVAL
                }
            }
            val registry = object : NexoControlRegistry(auth) {}
            registry.registerProvider(CurrentModelControlProvider(SettingsDataStore, catalog))
            registry.registerProvider(ModelCatalogControlProvider(SettingsDataStore, catalog))
            assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", runCatching {
                registry.execute(context, key, args)
            }.exceptionOrNull()?.message)
            assertEquals(initial.copy(revision = initial.revision + 1L), SettingsDataStore.modelOrderSnapshot())
        }
    }

    @Test
    fun legacyOrderReceiptWithoutProviderMemoryRemainsUndoable() = runBlocking {
        val plane = NexoSettingsControlPlane.get(context)
        val first = ModelCandidateBinding(PRIMARY_PROVIDER, PRIMARY_MODEL)
        val second = ModelCandidateBinding(ROUTE_PROVIDER, ROUTE_MODEL)
        RuntimeConfigRepository.setModelCandidateSettings(ModelCandidateSettings(candidates = listOf(first, second)))
        val request = JSONObject().put("providerId", ROUTE_PROVIDER).put("modelId", ROUTE_MODEL)
        val receipt = plane.applyJson("settings.current_model", request, SettingsActorKind.LOCAL_USER)
        val oldBefore = receipt.getJSONObject("before").also { it.remove("providerSelections") }
        val oldAfter = receipt.getJSONObject("after").also { it.remove("providerSelections") }
        val id = NexoAppControlAuditStore(context).append(
            "execute", "settings.current_model", request, true, durationMs = 1L,
            before = oldBefore, after = oldAfter, phase = "APPLIED",
        ).getString("id")
        plane.rollbackJson(id, SettingsActorKind.LOCAL_USER)
        assertEquals(PRIMARY_MODEL, SettingsDataStore.modelOrderSnapshot().selectedModelId)
        assertEquals(ROUTE_MODEL, SettingsDataStore.selectedModelIdForProvider(ROUTE_PROVIDER))
    }

    @Test
    fun selectorKeepsPrimaryFirstAndRejectsEverythingOutsideEligibleSet() {
        val request = ModelCandidateRouteRequest(
            estimatedInputTokens = 1_000,
            requiredTools = true,
        )
        val primary = option("primary", tools = true, vision = false, window = null)
        val unauthorized = option("unauthorized", tools = true, authorized = false, priority = 0)
        val noTools = option("no-tools", tools = false, priority = 1)
        val eligible = option("eligible", tools = true, priority = 2)

        val primaryDecision = ModelCandidateSelector.select(
            primary,
            listOf(eligible, noTools, unauthorized),
            request,
        )
        assertEquals(ModelCandidateSource.PRIMARY, primaryDecision.selected?.source)

        val routed = ModelCandidateSelector.select(
            primary.copy(config = primary.config?.copy(supportsTools = false)),
            listOf(eligible, noTools, unauthorized),
            request,
        )
        assertEquals("eligible", routed.selected?.modelId)
        assertEquals(
            listOf("tools_required", "unauthorized", "tools_required"),
            routed.rejections.map { it.reason },
        )

        val noCandidate = ModelCandidateSelector.select(
            primary.copy(config = primary.config?.copy(supportsTools = false)),
            listOf(noTools, unauthorized),
            request,
        )
        assertNull(noCandidate.selected)
    }

    @Test
    fun chatRouteUsesPersistedCandidateOnlyWhenPrimaryFailsCapabilityRequirements() = runBlocking {
        val primary = RuntimeConfigRepository.buildRuntimeConfig(
            ProviderRepository.providerById(PRIMARY_PROVIDER)!!,
            ProviderRepository.providerById(PRIMARY_PROVIDER)!!.models.single(),
        ).copy(browserTools = true)
        RuntimeConfigRepository.setModelCandidateSettings(ModelCandidateSettings(
            enabled = true,
            candidates = listOf(ModelCandidateBinding(
                providerId = " $ROUTE_PROVIDER ",
                modelId = " $ROUTE_MODEL ",
                purpose = ModelCandidatePurpose.CHAT,
                minimumContextWindow = 50_000,
            )),
        ))

        val decision = RuntimeConfigRepository.routeChatRuntimeConfig(
            primary = primary,
            primaryModelId = PRIMARY_MODEL,
            requirements = ModelCandidateRouteRequest(
                purpose = ModelCandidatePurpose.CHAT,
                estimatedInputTokens = 1_000,
                requiredVision = true,
            ),
        )

        assertEquals(ModelCandidateSource.USER_CANDIDATE, decision.selected?.source)
        assertEquals(ROUTE_MODEL, decision.selected?.modelId)
        assertEquals("route-vision-api", decision.selected?.config?.model)
        assertEquals(true, decision.selected?.config?.browserTools)
        val persisted = RuntimeConfigRepository.modelCandidateSettings().candidates.single()
        assertEquals(ROUTE_PROVIDER, persisted.providerId)
        assertEquals(ModelCandidatePurpose.ALL, persisted.purpose)
        assertEquals(true, persisted.enabled)
    }

    @Test
    fun globalOrderAppliesToChatScheduledMeetingAndSubagentWithCapabilityFiltering() = runBlocking {
        val first = ModelCandidateBinding(PRIMARY_PROVIDER, PRIMARY_MODEL)
        val second = ModelCandidateBinding(ROUTE_PROVIDER, ROUTE_MODEL)
        SettingsDataStore.setModelCandidateSettings(ModelCandidateSettings(globalOrder = true, candidates = listOf(first, second)))
        val primary = requireNotNull(RuntimeConfigRepository.currentRuntimeConfig())
        assertEquals("primary-api", primary.model)
        val toolChild = RuntimeConfigRepository.subagentRuntimeConfig(primary, "default")
        assertEquals(SubagentConfigSource.CANDIDATE, toolChild.modelSource)
        assertEquals("route-vision-api", toolChild.config.model)
        val child = RuntimeConfigRepository.subagentRuntimeConfig(primary, "default", requiresTools = false)
        assertEquals(SubagentConfigSource.PRIMARY, child.modelSource)
        assertEquals(primary.model, child.config.model)
        val plain = ModelCandidateRouteRequest(estimatedInputTokens = 100)
        val historyWithImage = plain.copy(requiredVision = true)
        assertEquals(PRIMARY_MODEL, RuntimeConfigRepository.routeChatRuntimeConfig(primary, "", plain, pinned = false).selected?.modelId)
        assertEquals(ROUTE_MODEL, RuntimeConfigRepository.routeChatRuntimeConfig(primary, "", historyWithImage, pinned = false).selected?.modelId)
        assertEquals("route-vision-api", RuntimeConfigRepository.automationRuntimeConfig(primary, "default").config.model)
        for (purpose in listOf(ModelCandidatePurpose.MEETING, ModelCandidatePurpose.SUBAGENT)) {
            val resolved = RuntimeConfigRepository.subagentRuntimeConfig(
                primary, "default", candidatePurpose = purpose, requiresVision = true,
                explicitProviderId = PRIMARY_PROVIDER, explicitModelId = PRIMARY_MODEL,
            )
            assertEquals(SubagentConfigSource.CANDIDATE, resolved.modelSource)
            assertEquals("route-vision-api", resolved.config.model)
        }
        assertEquals(listOf("route-vision-api"), RuntimeConfigRepository.orderedFallbackConfigs(primary, plain).map { it.model })
        assertTrue(RuntimeConfigRepository.orderedFallbackConfigs(primary.copy(providerId = ROUTE_PROVIDER, model = "route-vision-api"), plain).isEmpty())
        RuntimeConfigRepository.setModelCandidateSettings(ModelCandidateSettings(candidates = listOf(second, first)))
        assertEquals("route-vision-api", RuntimeConfigRepository.currentRuntimeConfig()?.model)
        assertEquals(ROUTE_MODEL, RuntimeConfigRepository.modelCandidateSettings().candidates.first().modelId)
        assertEquals(PRIMARY_MODEL, RuntimeConfigRepository.routeChatRuntimeConfig(primary, PRIMARY_MODEL, plain, pinned = true).selected?.modelId)
    }

    @Test
    fun migrationPromotesOnlyPreviouslyEnabledBindingsAndKeepsOneOccurrencePerModel() {
        val primary = ModelCandidateBinding("provider", "main")
        val backup = ModelCandidateBinding("provider", "backup")
        val automation = ModelCandidateBinding("provider", "automation", purpose = ModelCandidatePurpose.AUTOMATION, priority = 0)
        val chat = ModelCandidateBinding("provider", "chat", priority = 9)
        val duplicate = chat.copy(purpose = ModelCandidatePurpose.ALL, priority = 10)
        val disabled = ModelCandidateBinding("provider", "disabled", enabled = false)
        val legacy = ModelCandidateSettings(enabled = true, candidates = listOf(chat, disabled, automation, duplicate))
        val migrated = migrateGlobalModelOrder(legacy, primary, backup, automationEnabled = false)
        assertEquals(listOf("main", "chat", "backup"), migrated.candidates.map { it.modelId })
        assertEquals(listOf(0, 1, 2), migrated.candidates.map { it.priority })
        assertTrue(migrated.candidates.all { it.purpose == ModelCandidatePurpose.ALL })
        // An ALL binding was also eligible for the enabled legacy automation pool.
        assertEquals(listOf("main", "automation", "chat", "backup"),
            migrateGlobalModelOrder(legacy.copy(enabled = false), primary, backup, automationEnabled = true).candidates.map { it.modelId })
        assertEquals(migrated, migrateGlobalModelOrder(migrated, backup, primary, automationEnabled = true))
    }

    @Test
    fun unavailableBackgroundBindingsUseConfiguredPool() = runBlocking {
        SettingsDataStore.setModelFallbackSettings(io.github.mangi.nexo.data.model.ModelFallbackSettings())
        SettingsDataStore.setModelCandidateSettings(ModelCandidateSettings(globalOrder = true, candidates = listOf(
            ModelCandidateBinding(ROUTE_PROVIDER, ROUTE_MODEL), ModelCandidateBinding(PRIMARY_PROVIDER, PRIMARY_MODEL),
        )))
        val primary = RuntimeConfigRepository.buildRuntimeConfig(
            requireNotNull(ProviderRepository.providerById(PRIMARY_PROVIDER)),
            requireNotNull(ProviderRepository.providerById(PRIMARY_PROVIDER)).models.single(),
        )
        SettingsDataStore.setModelRoleSettings(ModelRoleSettings(compactionProviderId = PRIMARY_PROVIDER, compactionModelId = PRIMARY_MODEL))
        assertEquals("primary-api", RuntimeConfigRepository.compactionRuntimeConfig(primary)?.model)
        SettingsDataStore.setModelRoleSettings(ModelRoleSettings(compactionProviderId = PRIMARY_PROVIDER, compactionModelId = "removed"))
        assertEquals("route-vision-api", RuntimeConfigRepository.compactionRuntimeConfig(primary)?.model)
        SettingsDataStore.setModelRoleSettings(ModelRoleSettings(learningModelId = "removed"))
        assertEquals("route-vision-api", RuntimeConfigRepository.modelRoleRuntimeConfig(
            io.github.mangi.nexo.data.model.ModelRolePurpose.LEARNING, primary,
        ).model)
        SettingsDataStore.setModelFallbackSettings(io.github.mangi.nexo.data.model.ModelFallbackSettings(backgroundPool = emptyList()))
        assertEquals(null, RuntimeConfigRepository.compactionRuntimeConfig(primary, io.github.mangi.nexo.data.model.ModelRoleBinding("removed")))
        SettingsDataStore.setModelFallbackSettings(io.github.mangi.nexo.data.model.ModelFallbackSettings())
    }

    private fun option(
        id: String,
        tools: Boolean,
        vision: Boolean = false,
        window: Int? = 100_000,
        authorized: Boolean = true,
        priority: Int = 0,
    ) = ModelCandidateRouteOption(
        providerId = "provider-$id",
        modelId = id,
        config = ModelConfig(
            baseUrl = "https://example.invalid/v1",
            apiKey = "",
            model = id,
            systemPrompt = "",
            contextWindow = window,
            supportsTools = tools,
            supportsImageInput = vision,
        ),
        source = if (id == "primary") ModelCandidateSource.PRIMARY else ModelCandidateSource.USER_CANDIDATE,
        authorized = authorized,
        priority = priority,
    )

    private companion object {
        const val PRIMARY_PROVIDER = "candidate-primary-provider"
        const val PRIMARY_MODEL = "candidate-primary-model"
        const val ROUTE_PROVIDER = "candidate-route-provider"
        const val ROUTE_MODEL = "candidate-route-model"
    }
}
