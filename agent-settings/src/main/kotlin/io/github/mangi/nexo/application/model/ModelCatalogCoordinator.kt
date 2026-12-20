package io.github.mangi.nexo.application.model

import android.content.Context
import io.github.mangi.nexo.agent.model.LocalEngineKind
import io.github.mangi.nexo.agent.model.ModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.repository.ProviderConnectionHealthStore
import io.github.mangi.nexo.data.repository.ProviderStore
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult
import io.github.mangi.nexo.data.repository.RuntimeModelConfiguration
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Keeps routing available during the initial load and rebinds flows when the process context changes. */
class ModelCatalogCoordinator(
    private val catalog: ProviderStore<*>,
    private val runtime: RuntimeModelConfiguration<*>,
    private val writer: ModelCatalogWriter,
    private val newRemoteModels: suspend (String, List<Model>) -> List<Model>,
    private val health: ProviderConnectionHealthStore,
    private val localModels: () -> Flow<List<LocalModelRecord>>,
    private val accountReady: (ProviderSetting) -> Boolean,
    private val primaryChanged: suspend (PrimaryModelChange) -> Unit,
    private val overrideStore: () -> ModelCatalogStore? = { null },
) {
    private val lock = Any()

    @Volatile
    private var hostStore: ModelCatalogStore? = null

    @Volatile
    private var hostScope: CoroutineScope? = null

    @Volatile
    private var boundAppContext: Context? = null

    private val store: ModelCatalogStore
        get() {
            overrideStore()?.let { return it }
            val appContext = catalog.preferences.applicationContext()
            val existing = hostStore
            if (existing != null && boundAppContext === appContext) return existing
            return synchronized(lock) {
                overrideStore()?.let { return@synchronized it }
                val current = hostStore
                if (current != null && boundAppContext === appContext) return@synchronized current
                hostScope?.cancel()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                runCatching { health.observe(appContext) }
                val created = ModelCatalogStore(
                    providersFlow = catalog.providersFlow(),
                    candidateSettingsFlow = catalog.preferences.modelCandidateSettingsFlow(),
                    roleSettingsFlow = catalog.preferences.modelRoleSettingsFlow(),
                    legacySettingsFlow = catalog.preferences.settingsFlow(),
                    fallbackSettingsFlow = catalog.preferences.modelFallbackSettingsFlow(),
                    speechSettingsFlow = catalog.preferences.speechSettingsFlow(),
                    providerHealthFlow = health.records,
                    modelHealthFlow = health.modelRecords,
                    localModelsFlow = localModels(),
                    writer = writer,
                    scope = scope,
                    credentialChecker = ::hasUsableCredentials,
                    configBuilder = runtime::buildRuntimeConfig,
                    onPrimaryChanged = { change ->
                        runCatching { writer.syncRemotePreferences() }
                        runCatching { primaryChanged(change) }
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
        overrideStore()?.let { return it.ensureLoaded() }
        val active = store
        val current = active.snapshot.value
        if (current.loadState == CatalogLoadState.LOADED) return current
        writer.ensureDefaults()
        return active.ensureLoaded()
    }

    suspend fun currentPrimaryRuntimeConfig(): ModelConfig? {
        overrideStore()?.let { return it.resolveRuntimeConfig() }
        val snap = snapshot.value
        if (snap.loadState == CatalogLoadState.LOADED) {
            snap.primaryChat?.let { target ->
                return runtime.buildRuntimeConfig(target.provider, target.model)
                    .copy(fromGlobalModelOrder = target.fromGlobalOrder)
            }
        }
        return runtime.currentRuntimeConfig()
    }

    suspend fun resolveRuntimeConfig(modelId: String? = null): ModelConfig? {
        overrideStore()?.let { return it.resolveRuntimeConfig(modelId) }
        if (!modelId.isNullOrBlank()) {
            val snap = snapshot.value
            if (snap.loadState == CatalogLoadState.LOADED) {
                ModelRoleRouter.findUsableChatModel(
                    providers = snap.providers,
                    modelId = modelId,
                    credentialReady = snap.credentialReady,
                )?.let { return runtime.buildRuntimeConfig(it.provider, it.model) }
            }
            return runtime.runtimeConfigForSelection(modelId)
                ?: currentPrimaryRuntimeConfig()
        }
        return currentPrimaryRuntimeConfig()
    }

    suspend fun resolveBackgroundLightConfig(
        subtask: BackgroundLightSubtask = BackgroundLightSubtask.GENERAL,
        fallback: ModelConfig? = null,
        scopedCompactionBinding: ModelRoleBinding? = null,
    ): ModelConfig? {
        overrideStore()?.let {
            return it.resolveBackgroundLightConfig(subtask, fallback, scopedCompactionBinding)
        }
        val snap = snapshot.value
        if (snap.loadState == CatalogLoadState.LOADED) {
            return store.resolveBackgroundLightConfig(subtask, fallback, scopedCompactionBinding)
        }
        catalog.ensureBuiltInsMerged()
        val providers = catalog.allProviders()
        val roles = catalog.preferences.modelRoleSettings()
        val candidates = catalog.preferences.modelCandidateSettings()
        val legacy = catalog.preferences.settings()
        val credentialReady = providers.associate { it.id to hasUsableCredentials(it) }
        val fallbackSettings = catalog.preferences.modelFallbackSettings()
        val table = ModelRoleRouter.buildRoutingTable(
            providers = providers,
            candidateSettings = candidates,
            roleSettings = roles,
            legacySelectedProviderId = legacy.selectedProviderId,
            legacySelectedModelId = legacy.selectedModelId,
            fallbackSettings = fallbackSettings,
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
        return resolved?.let { runtime.buildRuntimeConfig(it.provider, it.model) }
            ?: fallback.takeIf { ModelRoleRouter.inheritsPrimary(roles, subtask, scopedCompactionBinding) }
            ?: ModelRoleRouter.resolveBackgroundPool(
                providers, table.effectiveCandidateSettings, fallbackSettings, credentialReady,
            )?.let { runtime.buildRuntimeConfig(it.provider, it.model) }
    }

    suspend fun resolveChatRoute(
        primary: ModelConfig,
        primaryModelId: String,
        requirements: ModelCandidateRouteRequest,
        pinned: Boolean = true,
        contextWindowLimit: Int? = null,
    ): ModelCandidateRouteDecision {
        overrideStore()?.let {
            return it.resolveChatRoute(primary, primaryModelId, requirements, pinned, contextWindowLimit)
        }
        val loaded = loadedOrUnavailable()
        if (loaded?.loadState == CatalogLoadState.LOADED) {
            return store.resolveChatRoute(primary, primaryModelId, requirements, pinned, contextWindowLimit)
        }
        return runtime.routeChatRuntimeConfig(
            primary = primary,
            primaryModelId = primaryModelId,
            requirements = requirements,
            pinned = pinned,
            contextWindowLimit = contextWindowLimit,
        )
    }
    fun cachedPool(primary: ModelConfig, requirements: ModelCandidateRouteRequest, group: io.github.mangi.nexo.data.model.ModelPool) =
        (overrideStore() ?: hostStore)?.resolveFallbackChain(primary, requirements, group).orEmpty()

    suspend fun gatewayPool(primary: ModelConfig, requirements: ModelCandidateRouteRequest, group: io.github.mangi.nexo.data.model.ModelPool): List<ModelConfig> {
        ensureLoadedSnapshot()
        return store.resolveFallbackChain(primary, requirements, group)
    }

    private suspend fun loadedOrUnavailable() = try {
        ensureLoadedSnapshot()
    } catch (_: java.io.IOException) {
        null
    }

    suspend fun resolveFallbackChain(
        primary: ModelConfig,
        requirements: ModelCandidateRouteRequest,
    ): List<ModelConfig> {
        overrideStore()?.let { return it.resolveFallbackChain(primary, requirements) }
        val loaded = loadedOrUnavailable()
        if (loaded?.loadState == CatalogLoadState.LOADED) {
            return store.resolveFallbackChain(primary, requirements)
        }
        return runtime.orderedFallbackConfigs(primary, requirements)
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

    suspend fun prepareRemoteImport(catalog: RemoteModelCatalog): RemoteCatalogUpdate =
        prepareCatalogUpdate(catalog, newRemoteModels, ::syncRemoteCatalog)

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

    fun hasUsableCredentials(provider: ProviderSetting): Boolean {
        if (!ProviderAuthModes.isOAuth(provider.authMode)) return provider.hasUsableConnection()
        if (!provider.isEnabled) return false
        return runCatching {
            accountReady(provider)
        }.getOrDefault(false)
    }

    fun isLocalBuiltInProvider(providerId: String?): Boolean =
        LocalEngineKind.isBuiltInLocalProviderId(providerId)

    /**
     * Deletes every failed model in [refs], clears its persisted health entry, and prunes any orphaned
     * or deleted bindings from the global fallback chain.
     */
    suspend fun deleteUnavailableModels(
        context: Context,
        refs: List<UnavailableModelRef>,
    ): Int {
        if (refs.isEmpty()) return 0
        val appContext = context.applicationContext
        var deletedCount = 0
        refs.forEach { ref ->
            deleteModel(ref.providerId, ref.modelId)
            withContext(Dispatchers.IO) {
                health.clearModel(appContext, ref.providerId, ref.modelId)
            }
            deletedCount += 1
        }
        val snapshot = this.snapshot.value
        val prunedCandidates = pruneUnavailableAndStaleCandidates(
            candidates = snapshot.candidateSettings.candidates,
            providers = snapshot.providers,
            removedRefs = refs,
        )
        if (prunedCandidates != snapshot.candidateSettings.candidates) {
            updateFallbackChain(prunedCandidates)
        }
        return deletedCount
    }

    fun close() {
        synchronized(lock) {
            hostScope?.cancel()
            hostScope = null
            hostStore = null
            boundAppContext = null
        }
    }
}
