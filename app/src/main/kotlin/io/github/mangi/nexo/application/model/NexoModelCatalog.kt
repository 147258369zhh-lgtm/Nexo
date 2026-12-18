package io.github.mangi.nexo.application.model

import android.content.Context
import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.LocalEngineKind
import io.github.mangi.nexo.agent.model.ModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.NexoLocalEngines
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.Settings
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.ModelRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * Android host singleton binding [ModelCatalogStore] to Room (`ProviderRepository`),
 * DataStore (`SettingsDataStore`), connection health, local models, and the local engine arbiter.
 */
internal object NexoModelCatalog {
    private val lock = Any()

    @Volatile
    private var testOverride: ModelCatalogStore? = null

    @Volatile
    private var hostStore: ModelCatalogStore? = null

    @Volatile
    private var hostScope: CoroutineScope? = null

    @Volatile
    private var boundAppContext: Context? = null

    val store: ModelCatalogStore
        get() {
            testOverride?.let { return it }
            val appContext = SettingsDataStore.applicationContext()
            val existing = hostStore
            if (existing != null && boundAppContext === appContext) return existing
            return synchronized(lock) {
                testOverride?.let { return@synchronized it }
                val current = hostStore
                if (current != null && boundAppContext === appContext) return@synchronized current
                hostScope?.cancel()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                runCatching { ProviderConnectionHealthStore.observe(appContext) }
                val created = ModelCatalogStore(
                    providersFlow = ProviderRepository.providersFlow(),
                    candidateSettingsFlow = SettingsDataStore.modelCandidateSettingsFlow(),
                    roleSettingsFlow = SettingsDataStore.modelRoleSettingsFlow(),
                    legacySettingsFlow = SettingsDataStore.settingsFlow(),
                    fallbackSettingsFlow = SettingsDataStore.modelFallbackSettingsFlow(),
                    speechSettingsFlow = SettingsDataStore.speechSettingsFlow(),
                    providerHealthFlow = ProviderConnectionHealthStore.records,
                    modelHealthFlow = ProviderConnectionHealthStore.modelRecords,
                    localModelsFlow = LocalModelRepository.models,
                    writer = AndroidModelCatalogWriter,
                    scope = scope,
                    credentialChecker = ::hasUsableCredentials,
                    configBuilder = RuntimeConfigRepository::buildRuntimeConfig,
                    onPrimaryChanged = { change ->
                        runCatching { RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance) }
                        runCatching {
                            NexoLocalEngines.arbiter.onPrimaryModelChanged(
                                isLocalBuiltIn = change.isLocalBuiltIn,
                                providerId = change.current?.providerId,
                            )
                        }
                    },
                )
                boundAppContext = appContext
                hostScope = scope
                hostStore = created
                created
            }
        }

    val snapshot: StateFlow<ModelCatalogSnapshot>
        get() = store.snapshot

    suspend fun ensureLoadedSnapshot(): ModelCatalogSnapshot {
        testOverride?.let { return it.ensureLoaded() }
        val active = store
        val current = active.snapshot.value
        if (current.loadState == CatalogLoadState.LOADED) return current
        RuntimeConfigRepository.ensureDefaults(NexoApp.serviceInstance)
        return active.ensureLoaded()
    }

    suspend fun currentPrimaryRuntimeConfig(): ModelConfig? {
        testOverride?.let { return it.resolveRuntimeConfig() }
        val snap = snapshot.value
        if (snap.loadState == CatalogLoadState.LOADED) {
            snap.primaryChat?.let { target ->
                return RuntimeConfigRepository.buildRuntimeConfig(target.provider, target.model)
                    .copy(fromGlobalModelOrder = target.fromGlobalOrder)
            }
        }
        return RuntimeConfigRepository.currentRuntimeConfig()
    }

    suspend fun resolveRuntimeConfig(modelId: String? = null): ModelConfig? {
        testOverride?.let { return it.resolveRuntimeConfig(modelId) }
        if (!modelId.isNullOrBlank()) {
            val snap = snapshot.value
            if (snap.loadState == CatalogLoadState.LOADED) {
                ModelRoleRouter.findUsableChatModel(
                    providers = snap.providers,
                    modelId = modelId,
                    credentialReady = snap.credentialReady,
                )?.let { return RuntimeConfigRepository.buildRuntimeConfig(it.provider, it.model) }
            }
            return RuntimeConfigRepository.runtimeConfigForSelection(modelId)
                ?: currentPrimaryRuntimeConfig()
        }
        return currentPrimaryRuntimeConfig()
    }

    suspend fun resolveBackgroundLightConfig(
        subtask: BackgroundLightSubtask = BackgroundLightSubtask.GENERAL,
        fallback: ModelConfig? = null,
        scopedCompactionBinding: ModelRoleBinding? = null,
    ): ModelConfig? {
        testOverride?.let {
            return it.resolveBackgroundLightConfig(subtask, fallback, scopedCompactionBinding)
        }
        val snap = snapshot.value
        if (snap.loadState == CatalogLoadState.LOADED) {
            return store.resolveBackgroundLightConfig(subtask, fallback, scopedCompactionBinding)
        }
        ProviderRepository.ensureBuiltInsMerged()
        val providers = ProviderRepository.allProviders()
        val roles = SettingsDataStore.modelRoleSettings()
        val candidates = SettingsDataStore.modelCandidateSettings()
        val legacy = SettingsDataStore.settings()
        val credentialReady = providers.associate { it.id to hasUsableCredentials(it) }
        val table = ModelRoleRouter.buildRoutingTable(
            providers = providers,
            candidateSettings = candidates,
            roleSettings = roles,
            legacySelectedProviderId = legacy.selectedProviderId,
            legacySelectedModelId = legacy.selectedModelId,
            fallbackSettings = SettingsDataStore.modelFallbackSettings(),
            credentialReady = credentialReady,
        )
        val resolved = ModelRoleRouter.resolveBackgroundLight(
            providers = providers,
            roleSettings = roles,
            primary = table.primaryChat,
            subtask = subtask,
            scopedCompactionBinding = scopedCompactionBinding,
            credentialReady = credentialReady,
        )
        return resolved?.let { RuntimeConfigRepository.buildRuntimeConfig(it.provider, it.model) }
            ?: fallback.takeIf { ModelRoleRouter.inheritsPrimary(roles, subtask, scopedCompactionBinding) }
    }

    suspend fun resolveChatRoute(
        primary: ModelConfig,
        primaryModelId: String,
        requirements: ModelCandidateRouteRequest,
        pinned: Boolean = true,
        contextWindowLimit: Int? = null,
    ): ModelCandidateRouteDecision {
        testOverride?.let {
            return it.resolveChatRoute(primary, primaryModelId, requirements, pinned, contextWindowLimit)
        }
        val loaded = runCatching { ensureLoadedSnapshot() }.getOrNull()
        if (loaded?.loadState == CatalogLoadState.LOADED) {
            return store.resolveChatRoute(primary, primaryModelId, requirements, pinned, contextWindowLimit)
        }
        return RuntimeConfigRepository.routeChatRuntimeConfig(
            primary = primary,
            primaryModelId = primaryModelId,
            requirements = requirements,
            pinned = pinned,
            contextWindowLimit = contextWindowLimit,
        )
    }

    suspend fun resolveFallbackChain(
        primary: ModelConfig,
        requirements: ModelCandidateRouteRequest,
    ): List<ModelConfig> {
        testOverride?.let { return it.resolveFallbackChain(primary, requirements) }
        val loaded = runCatching { ensureLoadedSnapshot() }.getOrNull()
        if (loaded?.loadState == CatalogLoadState.LOADED) {
            return store.resolveFallbackChain(primary, requirements)
        }
        return RuntimeConfigRepository.orderedFallbackConfigs(primary, requirements)
    }

    suspend fun selectPrimary(providerId: String, modelId: String): Boolean =
        store.selectPrimary(providerId, modelId)

    suspend fun selectProvider(providerId: String): Boolean =
        store.selectProvider(providerId)

    suspend fun updateFallbackChain(candidates: List<ModelCandidateBinding>) =
        store.updateFallbackChain(candidates)

    suspend fun updateRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) =
        store.updateRoleBinding(keyPrefix, binding)

    suspend fun updateVisionFallback(binding: ModelRoleBinding?) =
        store.updateVisionFallback(binding)

    suspend fun updateLocalVoiceModel(recordId: String?) =
        store.updateLocalVoiceModel(recordId)

    suspend fun updateFloatingAssistantEffort(effort: ReasoningEffort?) =
        store.updateFloatingAssistantEffort(effort)

    suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String> = catalog.models.mapTo(mutableSetOf()) { it.modelId },
    ): RemoteModelSyncResult = store.syncRemoteCatalog(catalog, adoptedModelIds)

    suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int =
        store.addDiscoveredCatalog(catalog)

    suspend fun deleteProvider(providerId: String) =
        store.deleteProvider(providerId)

    suspend fun resetBuiltIn(providerId: String) =
        store.resetBuiltIn(providerId)

    suspend fun deleteModel(providerId: String, modelId: String) =
        store.deleteModel(providerId, modelId)

    suspend fun deleteModels(providerId: String, modelIds: Set<String>) =
        store.deleteModels(providerId, modelIds)

    internal fun hasUsableCredentials(provider: ProviderSetting): Boolean {
        if (!ProviderAuthModes.isOAuth(provider.authMode)) return provider.hasUsableConnection()
        if (!provider.isEnabled) return false
        return runCatching {
            ProviderCredentialRepository.account(provider.id, provider.authMode)?.let { account ->
                !account.needsReauthentication && account.planEnabled
            } == true
        }.getOrDefault(false)
    }

    internal fun isLocalBuiltInProvider(providerId: String?): Boolean =
        LocalEngineKind.isBuiltInLocalProviderId(providerId)

    @VisibleForTesting
    internal fun overrideForTesting(store: ModelCatalogStore) {
        testOverride = store
    }

    @VisibleForTesting
    internal fun resetForTesting() {
        testOverride = null
        synchronized(lock) {
            hostScope?.cancel()
            hostScope = null
            hostStore = null
            boundAppContext = null
        }
    }

    private object AndroidModelCatalogWriter : ModelCatalogWriter {
        override suspend fun ensureDefaults() {
            RuntimeConfigRepository.ensureDefaults(NexoApp.serviceInstance)
        }

        override suspend fun setGlobalOrder(settings: ModelCandidateSettings) {
            RuntimeConfigRepository.setModelCandidateSettings(settings)
        }

        override suspend fun setLegacySelection(providerId: String?, modelId: String?) {
            SettingsDataStore.setSelection(providerId, modelId)
        }

        override suspend fun promoteGlobalModel(providerId: String, modelId: String): Boolean {
            val result = NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
                "settings.current_model",
                JSONObject().put("providerId", providerId).put("modelId", modelId),
                SettingsActorKind.LOCAL_USER,
            )
            return result.optBoolean("selected", true)
        }

        override suspend fun setRoleSettings(settings: ModelRoleSettings) {
            RuntimeConfigRepository.setModelRoleSettings(settings)
        }

        override suspend fun setRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) {
            RuntimeConfigRepository.setModelRoleBinding(keyPrefix, binding)
        }

        override suspend fun setFloatingAssistantEffort(effort: ReasoningEffort?) {
            RuntimeConfigRepository.setFloatingAssistantEffort(effort)
        }

        override suspend fun setLocalVoiceModelId(recordId: String?) {
            NexoSettingsControlPlane.get(SettingsDataStore.applicationContext()).applyJson(
                "settings.model_roles",
                JSONObject().put("localVoiceModelId", recordId ?: JSONObject.NULL),
                SettingsActorKind.LOCAL_USER,
            )
        }

        override suspend fun syncRemoteCatalog(
            catalog: RemoteModelCatalog,
            adoptedModelIds: Set<String>,
        ): RemoteModelSyncResult = ModelRepository.syncRemoteCatalog(catalog, adoptedModelIds)

        override suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int =
            ModelRepository.addDiscoveredCatalog(catalog)

        override suspend fun deleteProvider(providerId: String) {
            ProviderRepository.deleteProvider(providerId)
        }

        override suspend fun resetBuiltIn(providerId: String) {
            ProviderRepository.resetBuiltIn(providerId)
        }

        override suspend fun deleteModel(providerId: String, modelId: String) {
            ModelRepository.deleteModel(providerId, modelId)
        }

        override suspend fun deleteModels(providerId: String, modelIds: Set<String>) {
            ModelRepository.deleteModels(providerId, modelIds)
        }

        override suspend fun repairSelection(): Settings = ProviderRepository.repairSelection()

        override suspend fun syncRemotePreferences() {
            RuntimeConfigRepository.syncToRemotePreferences(NexoApp.serviceInstance)
        }
    }
}
