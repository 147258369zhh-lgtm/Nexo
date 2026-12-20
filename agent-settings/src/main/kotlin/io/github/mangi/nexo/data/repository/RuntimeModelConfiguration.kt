package io.github.mangi.nexo.data.repository

import android.content.SharedPreferences
import io.github.mangi.nexo.agent.model.ModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.ModelRoleRouter
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRolePurpose
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.SubagentSettings
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.selectedOrFirstModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

class RuntimeModelConfiguration<S : Any>(
    private val catalog: ProviderStore<*>,
    private val applyLocal: suspend (String, JSONObject) -> Unit,
    private val useBuiltinDefaults: (String) -> Boolean,
    private val remotePreferences: (S?) -> SharedPreferences?,
    snapshotKey: String,
    compactionEnabled: () -> Boolean,
    subagentsEnabled: () -> Boolean,
    oauthReady: (ProviderSetting) -> Boolean,
) : RuntimeModelRouting(compactionEnabled, subagentsEnabled, oauthReady) {
    private val snapshots = RuntimeConfigSnapshotStore(snapshotKey)
    private val settingsJson = Json { encodeDefaults = true }
    private val defaultsMutex = Mutex()
    private var localDefaultsReady = false
    private var defaultsServiceSynced = false
    private var lastDefaultsService: S? = null

    fun selectedProviderIdFlow() = catalog.preferences.selectedProviderIdFlow()

    fun selectedModelIdFlow() = catalog.preferences.selectedModelIdFlow()

    fun subagentSettingsFlow() = catalog.preferences.subagentSettingsFlow()

    suspend fun subagentSettings() = catalog.preferences.subagentSettings()

    suspend fun setSubagentSettings(settings: SubagentSettings) {
        applyLocal(
            "settings.subagents", JSONObject().put("value", JSONObject(settingsJson.encodeToString(settings))),
        )
    }

    fun modelCandidateSettingsFlow() = catalog.preferences.modelCandidateSettingsFlow()

    suspend fun modelCandidateSettings(): ModelCandidateSettings = catalog.preferences.modelCandidateSettings()

    suspend fun setModelCandidateSettings(settings: ModelCandidateSettings) {
        applyLocal(
            "settings.model_candidates",
            candidateSettingsPayload(settings),
        )
    }

    fun modelRoleSettingsFlow() = catalog.preferences.modelRoleSettingsFlow()

    suspend fun modelRoleSettings(): ModelRoleSettings = catalog.preferences.modelRoleSettings()

    suspend fun promptOptimizationRuntimeConfig(settings: ModelRoleSettings): ModelConfig? {
        if (settings.promptOptimizationModelId == null) return null
        catalog.ensureBuiltInsMerged()
        return resolvePromptOptimizationConfig(settings, catalog.allProviders())
    }

    suspend fun setModelRoleSettings(settings: ModelRoleSettings) {
        applyLocal(
            "settings.model_roles",
            roleSettingsPayload(settings),
        )
    }

    /** Patch a single allow-listed field pair through the audited settings control plane. */
    suspend fun setModelRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) {
        applyLocal(
            "settings.model_roles",
            JSONObject()
                .put("${keyPrefix}ProviderId", binding?.providerId ?: JSONObject.NULL)
                .put("${keyPrefix}ModelId", binding?.modelId ?: JSONObject.NULL),
        )
    }

    suspend fun setFloatingAssistantEffort(effort: ReasoningEffort?) {
        applyLocal(
            "settings.model_roles", JSONObject().put("floatingAssistantEffort", effort?.wireValue ?: JSONObject.NULL),
        )
    }

    suspend fun floatingAssistantRuntimeConfig(): ModelConfig? {
        val role = EntryTextModelRole.FLOATING_ASSISTANT
        val config = entryTextRuntimeConfig(role) ?: return null
        val effort = ReasoningEffort.fromWireValue(modelRoleSettings().floatingAssistantEffort)
            ?.let { config.reasoningCapabilities?.normalize(it) } ?: return config
        return config.copy(reasoningEffort = effort, thinkingEnabled = effort.enablesReasoning)
    }

    /** Prefer a dedicated binding without mutating the active selection or the global order. */
    suspend fun entryTextRuntimeConfig(role: EntryTextModelRole): ModelConfig? {
        if (role != EntryTextModelRole.FLOATING_ASSISTANT) return currentRuntimeConfig()
        val binding = modelRoleSettings().entryBinding(role) ?: return currentRuntimeConfig()
        catalog.ensureBuiltInsMerged()
        val selectable = catalog.allProviders().filter(::isReady)
        val selected = resolveEntryTextModel(role, binding, selectable)
        return selected?.let { buildRuntimeConfig(it.provider, it.model) } ?: currentRuntimeConfig()
    }

    /** Inherit the current chat model only when no compression or auxiliary binding was selected. */
    suspend fun compactionRuntimeConfig(
        primary: ModelConfig,
        scopedBinding: ModelRoleBinding? = null,
    ): ModelConfig? {
        catalog.ensureBuiltInsMerged()
        val providers = catalog.allProviders()
        val settings = modelRoleSettings()
        val resolved = ModelRoleRouter.resolveBackgroundLight(
            providers, settings, primary = null, BackgroundLightSubtask.COMPACTION, scopedBinding, credentialReadyMap(providers),
        )
        return resolved?.let { buildRuntimeConfig(it.provider, it.model) }
            ?: primary.takeIf { ModelRoleRouter.inheritsPrimary(settings, BackgroundLightSubtask.COMPACTION, scopedBinding) }
            ?: backgroundPoolConfig(providers, settings)
    }

    /** Resolve a maintenance purpose without changing the active chat model. */
    suspend fun modelRoleRuntimeConfig(
        purpose: ModelRolePurpose,
        primary: ModelConfig,
    ): ModelConfig {
        catalog.ensureBuiltInsMerged()
        val providers = catalog.allProviders()
        val settings = modelRoleSettings()
        val subtask = BackgroundLightSubtask.fromPurpose(purpose)
        val resolved = ModelRoleRouter.resolveBackgroundLight(
            providers, settings, primary = null, subtask, credentialReady = credentialReadyMap(providers),
        )
        return resolved?.let { buildRuntimeConfig(it.provider, it.model) }
            ?: primary.takeIf { ModelRoleRouter.inheritsPrimary(settings, subtask) }
            ?: backgroundPoolConfig(providers, settings)
            ?: throw io.github.mangi.nexo.agent.model.AgentModelFailure(
                "AUXILIARY_MODEL_UNAVAILABLE", false, "配置的辅助模型不可用，已暂停本次辅助任务。",
            )
    }

    private suspend fun backgroundPoolConfig(
        providers: List<ProviderSetting>,
        roles: ModelRoleSettings,
    ): ModelConfig? {
        val legacy = catalog.preferences.settings()
        val fallback = catalog.preferences.modelFallbackSettings()
        val credentials = credentialReadyMap(providers)
        val table = ModelRoleRouter.buildRoutingTable(
            providers, modelCandidateSettings(), roles, legacy.selectedProviderId, legacy.selectedModelId,
            fallback, credentialReady = credentials,
        )
        return ModelRoleRouter.resolveBackgroundPool(providers, table.effectiveCandidateSettings, fallback, credentials)
            ?.let { buildRuntimeConfig(it.provider, it.model) }
    }

    /** Select a pinned model first, otherwise use the persisted global order. */
    suspend fun routeChatRuntimeConfig(
        primary: ModelConfig, primaryModelId: String,
        requirements: ModelCandidateRouteRequest, pinned: Boolean = true, contextWindowLimit: Int? = null,
    ): ModelCandidateRouteDecision {
        val providers = catalog.allProviders()
        return routeChat(
            primary, primaryModelId, requirements, pinned, contextWindowLimit,
            providers, modelCandidateSettings(), modelRoleSettings().normalized(),
        )
    }

    /** Return only later entries for a shared route; an override falls back from the head. */
    suspend fun orderedFallbackConfigs(
        primary: ModelConfig, requirements: ModelCandidateRouteRequest,
    ): List<ModelConfig> {
        val providers = catalog.allProviders()
        val legacy = catalog.preferences.settings()
        return orderedFallbacks(
            primary, requirements, providers, modelCandidateSettings(), modelRoleSettings(),
            catalog.preferences.modelFallbackSettings(), legacy.selectedProviderId, legacy.selectedModelId,
        )
    }

    /**
     * 解析 Subagent 实际运行所用的模型配置。
     *
     * 指定了独立子模型且该模型仍处于启用状态时优先使用子模型，否则平滑回退到主模型；
     * 工具开关继承父请求，并强制关闭 `subagentTools` 防止递归派发。
     * 会议参与者复用同一解析链，但显式传入 `MEETING` 用途与自己的候选路由开关。
     */
    suspend fun subagentRuntimeConfig(
        primaryConfig: ModelConfig,
        profileName: String,
        explicitProviderId: String? = null,
        explicitModelId: String? = null,
        explicitReasoningEffort: ReasoningEffort? = null,
        allowCandidateRouting: Boolean = false,
        candidatePurpose: ModelCandidatePurpose = ModelCandidatePurpose.SUBAGENT,
        requiresTools: Boolean = true,
        requiresVision: Boolean = false,
        estimatedInputTokens: Int = 0,
    ): ResolvedSubagentConfig {
        catalog.ensureBuiltInsMerged()
        val providers = catalog.allProviders()
        val legacySelection = catalog.preferences.settings()
        migrateModelOrder(providers, legacySelection.selectedProviderId, legacySelection.selectedModelId)
        return resolveSubagentRuntimeConfig(
            primaryConfig = primaryConfig,
            settings = catalog.preferences.subagentSettings(),
            providers = providers,
            profileName = profileName,
            explicitProviderId = explicitProviderId,
            explicitModelId = explicitModelId,
            explicitReasoningEffort = explicitReasoningEffort,
            allowCandidateRouting = allowCandidateRouting,
            candidatePurpose = candidatePurpose,
            requiresTools = requiresTools,
            requiresVision = requiresVision,
            estimatedInputTokens = estimatedInputTokens,
            candidateSettings = catalog.preferences.modelCandidateSettings(),
            fallbackSettings = catalog.preferences.modelFallbackSettings(),
            useBuiltinDefaults = useBuiltinDefaults(profileName),
        )
    }

    /** Scheduled runs share the global order, not a separate opt-in pool. */
    suspend fun automationRuntimeConfig(
        primaryConfig: ModelConfig,
        profileName: String,
        requiresTools: Boolean = true,
        requiresVision: Boolean = false,
        estimatedInputTokens: Int = 0,
    ): ResolvedSubagentConfig {
        return subagentRuntimeConfig(
            primaryConfig = primaryConfig,
            profileName = profileName,
            candidatePurpose = ModelCandidatePurpose.AUTOMATION,
            requiresTools = requiresTools,
            requiresVision = requiresVision,
            estimatedInputTokens = estimatedInputTokens,
        )
    }

    suspend fun selectedProvider(): ProviderSetting? {
        val settings = catalog.repairSelection()
        return settings.selectedProviderId?.let { catalog.providerById(it) }
    }

    suspend fun setSelectedProviderId(id: String?) {
        val settings = catalog.preferences.settings()
        val provider = id?.let { catalog.providerById(it) }
            ?.takeIf { it.isEnabled }
        val activeModel = provider
            ?.takeIf { it.id == settings.selectedProviderId }
            ?.models
            ?.firstOrNull { it.id == settings.selectedModelId && it.isEnabled && it.isChatModel() }
        val rememberedModelId = provider?.let {
            catalog.preferences.selectedModelIdForProvider(it.id)
        }
        val model = activeModel ?: provider?.selectedOrFirstModel(rememberedModelId)
        if (model != null) applyLocal(
            "settings.current_model", JSONObject().put("providerId", provider?.id).put("modelId", model.id),
        )
        else catalog.preferences.setSelection(null, null)
        catalog.repairSelection()
    }

    suspend fun setSelectedModelId(id: String?) {
        val provider = id?.let { catalog.providerByModelId(it) }
            ?.takeIf { it.isEnabled }
        val model = provider?.models?.firstOrNull { it.id == id && it.isEnabled && it.isChatModel() }
        if (model != null) applyLocal(
            "settings.current_model", JSONObject().put("providerId", provider?.id).put("modelId", model.id),
        )
        else catalog.preferences.setSelection(null, null)
        catalog.repairSelection()
    }

    suspend fun currentRuntimeConfig(): ModelConfig? {
        catalog.ensureBuiltInsMerged()
        val settings = catalog.repairSelection()
        val providers = catalog.allProviders()
        migrateModelOrder(providers, settings.selectedProviderId, settings.selectedModelId)
        val table = ModelRoleRouter.buildRoutingTable(
            providers = providers,
            candidateSettings = modelCandidateSettings(),
            legacySelectedProviderId = settings.selectedProviderId,
            legacySelectedModelId = settings.selectedModelId,
            credentialReady = credentialReadyMap(providers),
        )
        val primary = table.primaryChat ?: return null
        return buildRuntimeConfig(primary.provider, primary.model).copy(fromGlobalModelOrder = primary.fromGlobalOrder)
    }

    private suspend fun migrateModelOrder(providers: List<ProviderSetting>, providerId: String?, modelId: String?) {
        val legacyPrimary = providers.enabledModel(modelId, providerId) ?: providers.asSequence()
            .filter(ProviderSetting::hasUsableConnection)
            .mapNotNull { provider -> provider.selectedOrFirstModel(null)?.let { ProviderModel(provider, it) } }
            .firstOrNull() ?: return
        catalog.preferences.persistInheritedModelOrder(ModelCandidateBinding(legacyPrimary.provider.id, legacyPrimary.model.id))
    }

    /** 会话绑定的模型仍可用时使用它，否则回落到默认模型。 */
    suspend fun runtimeConfigFor(modelId: String?): ModelConfig? {
        catalog.ensureBuiltInsMerged()
        // Keep an explicit conversation binding even while its account needs sign-in.
        // Submission and automatic routing check credentials separately.
        catalog.allProviders().enabledModel(modelId)?.let { (provider, model) ->
            return buildRuntimeConfig(provider, model)
        }
        return currentRuntimeConfig()
    }

    /** A chat submission uses the model shown when the user pressed send. */
    suspend fun runtimeConfigForSelection(modelId: String?): ModelConfig? {
        if (modelId == null) return null
        catalog.ensureBuiltInsMerged()
        val selected = catalog.allProviders().filter(::isReady).enabledModel(modelId) ?: return null
        return buildRuntimeConfig(selected.provider, selected.model)
    }

    suspend fun oauthRuntimeConfigFor(
        providerId: String,
        authMode: String,
        modelName: String,
    ): ModelConfig? {
        if (!ProviderAuthModes.isOAuth(authMode)) return null
        val provider = catalog.providerById(providerId)
            ?.takeIf { it.isEnabled && it.authMode == authMode } ?: return null
        val model = provider.models.firstOrNull { it.isEnabled && it.isChatModel() && it.modelId == modelName } ?: return null
        return buildRuntimeConfig(provider, model)
    }

    suspend fun oemRuntimeConfigFor(
        providerId: String,
        authMode: String,
        modelName: String,
    ): ModelConfig? {
        if (providerId.isBlank() || modelName.isBlank()) return null
        if (authMode != ProviderAuthModes.API_KEY && !ProviderAuthModes.isOAuth(authMode)) return null
        val provider = catalog.providerById(providerId)
            ?.takeIf { it.authMode == authMode && it.hasUsableConnection() } ?: return null
        val model = provider.models.singleOrNull {
            it.isEnabled && it.isChatModel() && it.modelId.trim() == modelName
        } ?: return null
        val inGlobalModelOrder = modelCandidateSettings().candidates.any {
            it.enabled && it.providerId == provider.id && it.modelId == model.id
        }
        return buildRuntimeConfig(provider, model).copy(fromGlobalModelOrder = inGlobalModelOrder)
    }

    suspend fun syncToRemotePreferences(service: S?): Boolean {
        val prefs = remotePreferences(service) ?: return false
        val config = currentRuntimeConfig() ?: return snapshots.clearRuntimeConfig(prefs)
        return snapshots.writeRuntimeConfig(prefs, config)
    }

    suspend fun ensureDefaults(service: S?) = defaultsMutex.withLock {
        if (!localDefaultsReady) {
            catalog.ensureBuiltInsMerged()
            val selection = catalog.repairSelection()
            migrateModelOrder(catalog.allProviders(), selection.selectedProviderId, selection.selectedModelId)
            localDefaultsReady = true
        }
        if (service == null) return@withLock
        if (defaultsServiceSynced && lastDefaultsService === service) return@withLock
        if (syncToRemotePreferences(service)) {
            lastDefaultsService = service
            defaultsServiceSynced = true
        }
    }

    fun runtimeConfigJson(config: ModelConfig): String = snapshots.runtimeConfigJson(config)

    fun scrubLegacyHookSnapshot(prefs: SharedPreferences): Boolean = snapshots.scrubLegacyHookSnapshot(prefs)
}
