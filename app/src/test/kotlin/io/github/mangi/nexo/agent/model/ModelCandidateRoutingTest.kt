package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.datastore.SettingsDataStore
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
    fun dedicatedCompactionDoesNotSilentlyUseGlobalChatOrderWhenBindingIsUnavailable() = runBlocking {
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
        assertEquals(null, RuntimeConfigRepository.compactionRuntimeConfig(primary))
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
