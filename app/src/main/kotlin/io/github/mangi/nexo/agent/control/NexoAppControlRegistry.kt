package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import org.json.JSONArray
import io.github.mangi.nexo.agent.connector.connectorConfigStore
import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.connectionHealthFailure
import android.content.Context
import io.github.mangi.nexo.agent.mcp.mcpServerLifecycle
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.memory.MemoryMaintenanceScheduler
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.application.metrics.RunMetricsActions
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.learning.LearningRepository
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Stable, model-readable registry for operations owned by the Nexo app shell.
 * Feature modules register typed capabilities here instead of growing one central dispatcher.
 */
internal object NexoAppControlRegistry : NexoControlRegistry(NexoControlPolicyAdapter) {
    val tool = NexoAppControlTool(
        registry = this,
        settingsFor = { NexoSettingsControlPlane.get(it) },
        currentIdentity = { RuntimeInvocationScope.controller?.executionIdentity },
    )
    internal val settingsControls = StewardControls(
        registry = { NexoAppControlRegistry },
        providerStore = ProviderRepository,
        models = ModelRepository,
        probe = ProviderConnectionProbe,
        activate = {
            probeAndActivateModelRegistration(
                ProviderRepository, ModelRepository, SettingsDataStore,
                ProviderCredentialRepository::binding, ProviderCredentialRepository::isCurrent,
                NexoControlPolicyAdapter::effectiveMode, ::connectionHealthFailure,
            ) { context, provider, model -> ProviderConnectionProbe.test(context, provider, model).map { it.message } }
        },
        runtime = RuntimeConfigRepository,
        localModelCount = { LocalModelRepository.recordsForAbility().size },
        metricCount = { NexoMetricsDatabase.get(it).dao().records().size },
        hasExecutable = { TerminalRuntime.nativeExecutable(it) != null },
        wirelessStatus = { context ->
            val snapshot = WirelessAdbRuntime.connectionSnapshot(context)
            StewardControls.WirelessStatus(snapshot.paired, snapshot.connected)
        },
        rootGranted = { RootAccess.isGranted },
        accessibilityAvailable = { AgentAccessibilityBridge.isAvailable(it) },
        schedules = CustomPriceScheduleStore,
        prices = ::AgentTokenPriceStore,
    )

    private val modelSettings = ModelSettingsControlProvider(ProviderRepository, ModelRepository)
    val webToolsSettings = WebToolsSettingsControlProvider(io.github.mangi.nexo.data.repository.WebToolsSettingsRepository)
    val providerSettings = ProviderSettingsControlProvider(ProviderRepository)

    init {
        val catalog = ControlModelCatalog(
            ensureBuiltInsMerged = ProviderRepository::ensureBuiltInsMerged,
            allProviders = ProviderRepository::allProviders,
            providerByModelId = ProviderRepository::providerByModelId,
            providerById = ProviderRepository::providerById,
            currentRuntimeConfig = RuntimeConfigRepository::currentRuntimeConfig,
            primaryRuntimeConfig = NexoModelCatalog::currentPrimaryRuntimeConfig,
            credentialReady = NexoModelCatalog::hasUsableCredentials,
            configFor = RuntimeConfigRepository::buildRuntimeConfig,
        )
        registerProvider(ShellControlProvider(
            storage = SettingsDataStore,
            navigate = NexoAppControlEvents::navigate,
            permissionMode = AgentPermissionPolicy::mode,
            setPermissionMode = AgentPermissionPolicy::setMode,
            clearMemory = { AgentMemoryRepository.replaceAll("").revision },
        ))
        registerProvider(CurrentModelControlProvider(SettingsDataStore, catalog))
        registerProvider(AppearanceControlProvider(SettingsDataStore))
        registerProvider(ModelRoleControlProvider(
            SettingsDataStore, catalog, { LocalModelRepository.models.value },
            RuntimeConfigRepository::resolveEntryTextModel,
        ))
        registerProvider(StructuredSettingsControlProvider(
            SettingsDataStore, MemoryMaintenanceScheduler::saveSettings, SkillEvolution,
        ))
        registerProvider(io.github.mangi.nexo.agent.plugin2.pluginControls)
        registerProvider(io.github.mangi.nexo.agent.terminal.LinuxResourceControlProvider)
        registerProvider(BackupSettingsControlProvider)
        registerProvider(FileArchiveSettingsControlProvider)
        registerProvider(modelSettings)
        registerProvider(RuntimePreferenceControlProvider)
        registerProvider(ConnectorSettingsControlProvider(::connectorConfigStore))
        registerProvider(ApiConnectorSettingsControlProvider(
            io.github.mangi.nexo.agent.capability.ApiConnectorService.MUTATION_LOCK,
        ) { io.github.mangi.nexo.agent.capability.ApiConnectorService(it) })
        registerProvider(providerSettings)
        registerProvider(settingsControls)
        registerProvider(webToolsSettings)
        registerProvider(ModelCatalogControlProvider(SettingsDataStore, catalog))
        registerProvider(LocalModelsControlProvider(LocalModelRepository) {
            JSONArray(LocalSpeechRuntime.states.value.values.map { it.json() })
        })
        registerProvider(McpControlProvider(
            initialize = McpServerRepository::init,
            servers = McpServerRepository::servers,
            serverById = McpServerRepository::serverById,
            update = { expected, next -> McpServerRepository.update(expected, next) },
            setToolEnabled = McpServerRepository::setToolEnabled,
            stopLocal = McpServerManager::stopLocal,
            refresh = McpServerManager::refresh,
            delete = { mcpServerLifecycle.delete(it) },
        ))
        registerProvider(ApiConnectorStateControlProvider)
        registerProvider(SkillControlProvider(SkillRuntime::createIndexService))
        registerProvider(PromptControlProvider(PromptInjectionStore))
        registerProvider(SubagentControlProvider)
        registerProvider(MemoryReviewControlProvider(
            listEntries = { NexoCoreDatabase.get(it).memoryDao().entries() },
            reviewStore = { MemoryReviewRepository(NexoCoreDatabase.get(it)) },
        ))
        registerProvider(LearningControlProvider { LearningRepository.get(it) })
        registerProvider(HostStorageControlProvider)
        registerProvider(RuntimeStateControlProvider(
            metrics = RunMetricsActions::queries,
            runtimeConfig = RuntimeConfigRepository::currentRuntimeConfig,
            ledger = { NexoExecutionStore.get(it) },
            activeRuns = { context ->
                val active = AgentRuntimeClient(context, AndroidAgentLogger).queryActiveRuns()
                (active as? AgentRuntimeClient.ActiveRunsQuery.Known)?.runs
            },
        ))
    }

    suspend fun updateAppearance(context: Context, transform: (AppearanceSettings) -> AppearanceSettings): JSONObject =
        settingsMutationLock.withLock {
            val next = transform(SettingsDataStore.settings().appearance).normalized()
            val definition = definition("settings.appearance").copy(
                execute = { _, _ ->
                    SettingsDataStore.setAppearanceSettings(next)
                    next.toControlJson()
                },
            )
            executeDefinition(context, definition, next.toControlJson(),
                currentCoroutineContext()[SettingsControlOrigin], durable = true,
                approvedMode = AgentPermissionPolicy.effectiveMode())
        }

    internal suspend fun saveModel(context: Context, providerId: String, draft: io.github.mangi.nexo.data.model.Model): io.github.mangi.nexo.data.model.Model =
        settingsMutationLock.withLock {
            val normalized = draft.copy(id = draft.id.ifBlank { java.util.UUID.randomUUID().toString() })
            val parameters = modelSettings.uiParameters(providerId, normalized)
            var saved: io.github.mangi.nexo.data.model.Model? = null
            val definition = definition("settings.model.configure").copy(execute = { _, _ ->
                io.github.mangi.nexo.data.repository.ModelRepository.saveModel(providerId, normalized).also { saved = it }
                    .let(modelSettings::publicModel)
            })
            executeDefinition(context, definition, parameters, currentCoroutineContext()[SettingsControlOrigin], durable = true,
                approvedMode = AgentPermissionPolicy.effectiveMode())
            requireNotNull(saved)
        }

    internal suspend fun setRuntimePreferenceFromUi(context: Context, key: String, enabled: Boolean): JSONObject =
        settingsMutationLock.withLock {
            check(currentCoroutineContext()[SettingsControlOrigin]?.actor == SettingsActorKind.LOCAL_USER) { "LOCAL_UI_REQUIRED" }
            executeDefinition(context, definition(RuntimePreferenceControlProvider.id(key)), JSONObject().put("enabled", enabled),
                currentCoroutineContext()[SettingsControlOrigin], durable = true,
                approvedMode = AgentPermissionPolicy.effectiveMode())
        }
}
