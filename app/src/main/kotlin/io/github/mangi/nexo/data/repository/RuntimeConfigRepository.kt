package io.github.mangi.nexo.data.repository

import android.content.SharedPreferences
import io.github.libxposed.service.XposedService
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.agent.model.ModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.ModelRoleRouter
import io.github.mangi.nexo.config.HookPreferences
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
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

internal object RuntimeConfigRepository : RuntimeModelRouting(
    compactionEnabled = { Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED) },
    subagentsEnabled = { Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED) },
    oauthReady = { provider ->
        runCatching {
            ProviderCredentialRepository.account(provider.id, provider.authMode)
                ?.let { !it.needsReauthentication && it.planEnabled } == true
        }.getOrDefault(false)
    },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val defaultsMutex = Mutex()
    private var localDefaultsReady = false
    private var defaultsServiceSynced = false
    private var lastDefaultsService: XposedService? = null

    fun selectedProviderIdFlow() = SettingsDataStore.selectedProviderIdFlow()

    fun selectedModelIdFlow() = SettingsDataStore.selectedModelIdFlow()

    fun subagentSettingsFlow() = SettingsDataStore.subagentSettingsFlow()

    suspend fun subagentSettings() = SettingsDataStore.subagentSettings()

    suspend fun setSubagentSettings(settings: SubagentSettings) {
        NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.subagents", org.json.JSONObject().put("value", org.json.JSONObject(json.encodeToString(settings))),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER)
    }

    fun modelCandidateSettingsFlow() = SettingsDataStore.modelCandidateSettingsFlow()

    suspend fun modelCandidateSettings(): ModelCandidateSettings = SettingsDataStore.modelCandidateSettings()

    suspend fun setModelCandidateSettings(settings: ModelCandidateSettings) {
        val normalized = settings.copy(globalOrder = true).normalized()
        val candidates = org.json.JSONArray().also { array ->
            normalized.candidates.forEach { candidate ->
                array.put(org.json.JSONObject()
                    .put("providerId", candidate.providerId)
                    .put("modelId", candidate.modelId)
                    .put("enabled", candidate.enabled)
                    .put("purpose", candidate.purpose.name)
                    .put("requiredTools", candidate.requiredTools)
                    .put("requiredVision", candidate.requiredVision)
                    .put("minimumContextWindow", candidate.minimumContextWindow ?: org.json.JSONObject.NULL)
                    .put("priority", candidate.priority))
            }
        }
        NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.model_candidates",
            org.json.JSONObject().put("enabled", normalized.enabled).put("globalOrder", true).put("candidates", candidates),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER,
        )
    }

    fun modelRoleSettingsFlow() = SettingsDataStore.modelRoleSettingsFlow()

    suspend fun modelRoleSettings(): ModelRoleSettings = SettingsDataStore.modelRoleSettings()

    suspend fun promptOptimizationRuntimeConfig(settings: ModelRoleSettings): ModelConfig? {
        if (settings.promptOptimizationModelId == null) return null
        ProviderRepository.ensureBuiltInsMerged()
        return resolvePromptOptimizationConfig(settings, ProviderRepository.allProviders())
    }

    suspend fun setModelRoleSettings(settings: ModelRoleSettings) {
        NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.model_roles",
            org.json.JSONObject()
                .put("auxiliaryProviderId", settings.auxiliaryProviderId ?: org.json.JSONObject.NULL)
                .put("auxiliaryModelId", settings.auxiliaryModelId ?: org.json.JSONObject.NULL)
                .put("compactionProviderId", settings.compactionProviderId ?: org.json.JSONObject.NULL)
                .put("compactionModelId", settings.compactionModelId ?: org.json.JSONObject.NULL)
                .put("memoryProviderId", settings.memoryProviderId ?: org.json.JSONObject.NULL)
                .put("memoryModelId", settings.memoryModelId ?: org.json.JSONObject.NULL)
                .put("learningProviderId", settings.learningProviderId ?: org.json.JSONObject.NULL)
                .put("learningModelId", settings.learningModelId ?: org.json.JSONObject.NULL)
                .put("transcriptProviderId", settings.transcriptProviderId ?: org.json.JSONObject.NULL)
                .put("transcriptModelId", settings.transcriptModelId ?: org.json.JSONObject.NULL)
                .put("promptOptimizationProviderId", settings.promptOptimizationProviderId ?: org.json.JSONObject.NULL)
                .put("promptOptimizationModelId", settings.promptOptimizationModelId ?: org.json.JSONObject.NULL)
                .put("longMessageOptimizationEnabled", settings.longMessageOptimizationEnabled)
                .put("longMessageOptimizationThreshold", settings.longMessageOptimizationThreshold)
                .put("notebookProviderId", settings.notebookProviderId ?: org.json.JSONObject.NULL)
                .put("notebookModelId", settings.notebookModelId ?: org.json.JSONObject.NULL)
                .put("appManagerProviderId", settings.appManagerProviderId ?: org.json.JSONObject.NULL)
                .put("appManagerModelId", settings.appManagerModelId ?: org.json.JSONObject.NULL)
                .put("floatingAssistantProviderId", settings.floatingAssistantProviderId ?: org.json.JSONObject.NULL)
                .put("floatingAssistantModelId", settings.floatingAssistantModelId ?: org.json.JSONObject.NULL)
                .put("floatingAssistantEffort", settings.floatingAssistantEffort ?: org.json.JSONObject.NULL)
                .put("visionFallbackProviderId", settings.visionFallbackProviderId ?: org.json.JSONObject.NULL)
                .put("visionFallbackModelId", settings.visionFallbackModelId ?: org.json.JSONObject.NULL)
                .put("localVoiceModelId", settings.localVoiceModelId ?: org.json.JSONObject.NULL),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER,
        )
    }

    /** Patch a single allow-listed field pair through the audited settings control plane. */
    suspend fun setModelRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) {
        NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.model_roles",
            org.json.JSONObject()
                .put("${keyPrefix}ProviderId", binding?.providerId ?: org.json.JSONObject.NULL)
                .put("${keyPrefix}ModelId", binding?.modelId ?: org.json.JSONObject.NULL),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER,
        )
    }

    suspend fun setFloatingAssistantEffort(effort: io.github.mangi.nexo.data.model.ReasoningEffort?) {
        NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.model_roles", org.json.JSONObject().put("floatingAssistantEffort", effort?.wireValue ?: org.json.JSONObject.NULL),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER,
        )
    }

    suspend fun floatingAssistantRuntimeConfig(): ModelConfig? {
        val role = EntryTextModelRole.FLOATING_ASSISTANT
        val config = entryTextRuntimeConfig(role) ?: return null
        val effort = io.github.mangi.nexo.data.model.ReasoningEffort.fromWireValue(modelRoleSettings().floatingAssistantEffort)
            ?.let { config.reasoningCapabilities?.normalize(it) } ?: return config
        return config.copy(reasoningEffort = effort, thinkingEnabled = effort.enablesReasoning)
    }

    /** Prefer a dedicated binding without mutating the active selection or the global order. */
    suspend fun entryTextRuntimeConfig(role: EntryTextModelRole): ModelConfig? {
        val binding = modelRoleSettings().entryBinding(role) ?: return currentRuntimeConfig()
        ProviderRepository.ensureBuiltInsMerged()
        val selectable = ProviderRepository.allProviders().filter(::isReady)
        val selected = resolveEntryTextModel(role, binding, selectable)
        return selected?.let { buildRuntimeConfig(it.provider, it.model) } ?: currentRuntimeConfig()
    }

    /** Inherit the current chat model only when no compression or auxiliary binding was selected. */
    suspend fun compactionRuntimeConfig(
        primary: ModelConfig,
        scopedBinding: ModelRoleBinding? = null,
    ): ModelConfig? {
        ProviderRepository.ensureBuiltInsMerged()
        val providers = ProviderRepository.allProviders()
        val settings = modelRoleSettings()
        val resolved = ModelRoleRouter.resolveBackgroundLight(
            providers, settings, primary = null, BackgroundLightSubtask.COMPACTION, scopedBinding, credentialReadyMap(providers),
        )
        return resolved?.let { buildRuntimeConfig(it.provider, it.model) }
            ?: primary.takeIf { ModelRoleRouter.inheritsPrimary(settings, BackgroundLightSubtask.COMPACTION, scopedBinding) }
    }

    /** Resolve a maintenance purpose without changing the active chat model. */
    suspend fun modelRoleRuntimeConfig(
        purpose: ModelRolePurpose,
        primary: ModelConfig,
    ): ModelConfig {
        ProviderRepository.ensureBuiltInsMerged()
        val providers = ProviderRepository.allProviders()
        return resolveModelRoleRuntimeConfig(purpose, modelRoleSettings(), providers, primary, credentialReadyMap(providers))
    }

    /** Select a pinned model first, otherwise use the persisted global order. */
    suspend fun routeChatRuntimeConfig(
        primary: ModelConfig, primaryModelId: String,
        requirements: ModelCandidateRouteRequest, pinned: Boolean = true, contextWindowLimit: Int? = null,
    ): ModelCandidateRouteDecision {
        val providers = ProviderRepository.allProviders()
        return routeChat(
            primary, primaryModelId, requirements, pinned, contextWindowLimit,
            providers, modelCandidateSettings(), modelRoleSettings().normalized(),
        )
    }

    /** Return only later entries for a shared route; an override falls back from the head. */
    suspend fun orderedFallbackConfigs(
        primary: ModelConfig, requirements: ModelCandidateRouteRequest,
    ): List<ModelConfig> {
        val providers = ProviderRepository.allProviders()
        val legacy = SettingsDataStore.settings()
        return orderedFallbacks(
            primary, requirements, providers, modelCandidateSettings(), modelRoleSettings(),
            SettingsDataStore.modelFallbackSettings(), legacy.selectedProviderId, legacy.selectedModelId,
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
        ProviderRepository.ensureBuiltInsMerged()
        val providers = ProviderRepository.allProviders()
        val legacySelection = SettingsDataStore.settings()
        migrateModelOrder(providers, legacySelection.selectedProviderId, legacySelection.selectedModelId)
        return resolveSubagentRuntimeConfig(
            primaryConfig = primaryConfig,
            settings = SettingsDataStore.subagentSettings(),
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
            candidateSettings = SettingsDataStore.modelCandidateSettings(),
            fallbackSettings = SettingsDataStore.modelFallbackSettings(),
            useBuiltinDefaults = io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog.get(profileName)?.builtin != false,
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
        val settings = ProviderRepository.repairSelection()
        return settings.selectedProviderId?.let { ProviderRepository.providerById(it) }
    }

    suspend fun setSelectedProviderId(id: String?) {
        val settings = SettingsDataStore.settings()
        val provider = id?.let { ProviderRepository.providerById(it) }
            ?.takeIf { it.isEnabled }
        val activeModel = provider
            ?.takeIf { it.id == settings.selectedProviderId }
            ?.models
            ?.firstOrNull { it.id == settings.selectedModelId && it.isEnabled && it.isChatModel() }
        val rememberedModelId = provider?.let {
            SettingsDataStore.selectedModelIdForProvider(it.id)
        }
        val model = activeModel ?: provider?.selectedOrFirstModel(rememberedModelId)
        if (model != null) NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.current_model", org.json.JSONObject().put("providerId", provider?.id).put("modelId", model.id),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER)
        else SettingsDataStore.setSelection(null, null)
        ProviderRepository.repairSelection()
    }

    suspend fun setSelectedModelId(id: String?) {
        val provider = id?.let { ProviderRepository.providerByModelId(it) }
            ?.takeIf { it.isEnabled }
        val model = provider?.models?.firstOrNull { it.id == id && it.isEnabled && it.isChatModel() }
        if (model != null) NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
            "settings.current_model", org.json.JSONObject().put("providerId", provider?.id).put("modelId", model.id),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER)
        else SettingsDataStore.setSelection(null, null)
        ProviderRepository.repairSelection()
    }

    suspend fun currentRuntimeConfig(): ModelConfig? {
        ProviderRepository.ensureBuiltInsMerged()
        val settings = ProviderRepository.repairSelection()
        val providers = ProviderRepository.allProviders()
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
        SettingsDataStore.persistInheritedModelOrder(ModelCandidateBinding(legacyPrimary.provider.id, legacyPrimary.model.id))
    }

    /** 会话绑定的模型仍可用时使用它，否则回落到默认模型。 */
    suspend fun runtimeConfigFor(modelId: String?): ModelConfig? {
        ProviderRepository.ensureBuiltInsMerged()
        // Keep an explicit conversation binding even while its account needs sign-in.
        // Submission and automatic routing check credentials separately.
        ProviderRepository.allProviders().enabledModel(modelId)?.let { (provider, model) ->
            return buildRuntimeConfig(provider, model)
        }
        return currentRuntimeConfig()
    }

    /** A chat submission uses the model shown when the user pressed send. */
    suspend fun runtimeConfigForSelection(modelId: String?): ModelConfig? {
        if (modelId == null) return null
        ProviderRepository.ensureBuiltInsMerged()
        val selected = ProviderRepository.allProviders().filter(::isReady).enabledModel(modelId) ?: return null
        return buildRuntimeConfig(selected.provider, selected.model)
    }

    suspend fun oauthRuntimeConfigFor(
        providerId: String,
        authMode: String,
        modelName: String,
    ): ModelConfig? {
        if (!ProviderAuthModes.isOAuth(authMode)) return null
        val provider = ProviderRepository.providerById(providerId)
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
        val provider = ProviderRepository.providerById(providerId)
            ?.takeIf { it.authMode == authMode && it.hasUsableConnection() } ?: return null
        val model = provider.models.singleOrNull {
            it.isEnabled && it.isChatModel() && it.modelId.trim() == modelName
        } ?: return null
        val inGlobalModelOrder = modelCandidateSettings().candidates.any {
            it.enabled && it.providerId == provider.id && it.modelId == model.id
        }
        return buildRuntimeConfig(provider, model).copy(fromGlobalModelOrder = inGlobalModelOrder)
    }

    @Synchronized
    internal fun scrubLegacyHookSnapshot(prefs: SharedPreferences): Boolean = runCatching {
        val key = Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON
        if (!prefs.contains(key)) return@runCatching true
        val raw = runCatching { prefs.getString(key, null) }.getOrNull()
            ?: return@runCatching clearRuntimeConfig(prefs)
        val parsed = runCatching { json.decodeFromString<ModelConfig>(raw) }.getOrNull()
        val sanitized = parsed?.let(::runtimeConfigJson)
        when {
            sanitized == null -> clearRuntimeConfig(prefs)
            sanitized == raw -> true
            else -> prefs.edit().putString(key, sanitized).commit()
        }
    }.getOrDefault(false)

    suspend fun syncToRemotePreferences(service: XposedService?): Boolean {
        val prefs = HookPreferences.remotePreferencesForUi(service) ?: return false
        val config = currentRuntimeConfig() ?: return clearRuntimeConfig(prefs)
        return writeRuntimeConfig(prefs, config)
    }

    suspend fun ensureDefaults(service: XposedService?) = defaultsMutex.withLock {
        if (!localDefaultsReady) {
            ProviderRepository.ensureBuiltInsMerged()
            val selection = ProviderRepository.repairSelection()
            migrateModelOrder(ProviderRepository.allProviders(), selection.selectedProviderId, selection.selectedModelId)
            localDefaultsReady = true
        }
        if (service == null) return@withLock
        if (defaultsServiceSynced && lastDefaultsService === service) return@withLock
        if (syncToRemotePreferences(service)) {
            lastDefaultsService = service
            defaultsServiceSynced = true
        }
    }

    fun runtimeConfigJson(config: ModelConfig): String =
        json.encodeToString(config.forHookSnapshot())

    @Synchronized
    private fun writeRuntimeConfig(
        prefs: SharedPreferences,
        config: ModelConfig,
    ): Boolean =
        runCatching {
            prefs.edit()
                .putString(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON, runtimeConfigJson(config))
                .commit()
        }.getOrDefault(false)

    @Synchronized
    private fun clearRuntimeConfig(prefs: SharedPreferences): Boolean =
        runCatching {
            prefs.edit()
                .remove(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON)
                .commit()
        }.getOrDefault(false)
}
