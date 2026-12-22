package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.agent.model.ConversationContextWindowPolicy
import io.github.mangi.nexo.agent.model.LocalEngineKind
import io.github.mangi.nexo.agent.model.ModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.ModelCandidateRouteOption
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelCandidateSelector
import io.github.mangi.nexo.agent.model.ModelCandidateSource
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.Settings
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.selectedOrFirstModel
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.data.repository.ProviderHealthRecord
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface ModelCatalogWriter {
    suspend fun ensureDefaults() {}
    /** Commit the order and its legacy selection in one transaction. */
    suspend fun setGlobalOrder(settings: ModelCandidateSettings)
    suspend fun setLegacySelection(providerId: String?, modelId: String?)
    /** A successful promotion includes the legacy selection and per-provider memory. */
    suspend fun promoteGlobalModel(providerId: String, modelId: String): Boolean
    suspend fun setRoleSettings(settings: ModelRoleSettings)
    suspend fun setRoleBinding(keyPrefix: String, binding: ModelRoleBinding?)
    suspend fun setFloatingAssistantEffort(effort: ReasoningEffort?)
    suspend fun setLocalVoiceModelId(recordId: String?)
    suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String> = catalog.models.mapTo(mutableSetOf()) { it.modelId },
    ): RemoteModelSyncResult
    suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int
    suspend fun deleteProvider(providerId: String)
    suspend fun resetBuiltIn(providerId: String)
    suspend fun deleteModel(providerId: String, modelId: String)
    suspend fun deleteModels(providerId: String, modelIds: Set<String>)
    suspend fun repairSelection(): Settings
    suspend fun syncRemotePreferences() {}
}

data class PrimaryModelChange(
    val previous: ResolvedModelTarget?,
    val current: ResolvedModelTarget?,
    val isLocalBuiltIn: Boolean,
)

private data class CoreCatalogInputs(
    val providers: List<ProviderSetting>,
    val candidateSettings: ModelCandidateSettings,
    val roleSettings: ModelRoleSettings,
    val legacySettings: Settings,
    val fallbackSettings: ModelFallbackSettings,
)

private data class AuxCatalogInputs(
    val speechSettings: SpeechSettings,
    val providerHealth: Map<String, ProviderHealthRecord>,
    val modelHealth: Map<ModelHealthKey, ModelHealthRecord>,
    val localModels: List<LocalModelRecord>,
)

/**
 * Unified reactive single source of truth for providers, 5-role model routing, health, and
 * selection mutations. Keeps `fallbackChain[0]` atomically aligned with legacy
 * `selectedProviderId`/`selectedModelId` and notifies downstream runtime/engine observers.
 */
class ModelCatalogStore(
    private val providersFlow: Flow<List<ProviderSetting>>,
    private val candidateSettingsFlow: Flow<ModelCandidateSettings>,
    private val roleSettingsFlow: Flow<ModelRoleSettings>,
    private val legacySettingsFlow: Flow<Settings>,
    private val fallbackSettingsFlow: Flow<ModelFallbackSettings> = flowOf(ModelFallbackSettings()),
    private val speechSettingsFlow: Flow<SpeechSettings> = flowOf(SpeechSettings()),
    private val providerHealthFlow: Flow<Map<String, ProviderHealthRecord>> = flowOf(emptyMap()),
    private val modelHealthFlow: Flow<Map<ModelHealthKey, ModelHealthRecord>> = flowOf(emptyMap()),
    private val localModelsFlow: Flow<List<LocalModelRecord>> = flowOf(emptyList()),
    private val writer: ModelCatalogWriter,
    private val scope: CoroutineScope,
    private val credentialChecker: (ProviderSetting) -> Boolean = ProviderSetting::hasUsableConnection,
    private val configBuilder: (ProviderSetting, Model) -> ModelConfig,
    private val onPrimaryChanged: suspend (PrimaryModelChange) -> Unit = {},
) {
    private val mutationMutex = Mutex()
    private val revisionCounter = AtomicLong(0L)
    private val mutableSnapshot = MutableStateFlow(ModelCatalogSnapshot())
    val snapshot: StateFlow<ModelCatalogSnapshot> = mutableSnapshot.asStateFlow()

    private var hasLoadedOnce = false
    private var lastPrimary: ResolvedModelTarget? = null
    @Volatile
    private var collectorJob: Job? = null

    init {
        startCollector()
    }

    private fun startCollector() {
        val coreFlow = combine(
            providersFlow,
            candidateSettingsFlow,
            roleSettingsFlow,
            legacySettingsFlow,
            fallbackSettingsFlow,
        ) { providers, candidates, roles, legacy, fallback ->
            CoreCatalogInputs(providers, candidates, roles, legacy, fallback)
        }
        val auxFlow = combine(
            speechSettingsFlow,
            providerHealthFlow,
            modelHealthFlow,
            localModelsFlow,
        ) { speech, providerHealth, modelHealth, localModels ->
            AuxCatalogInputs(speech, providerHealth, modelHealth, localModels)
        }
        val next = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            combine(coreFlow, auxFlow) { core, aux ->
                ModelCatalogProjector.project(
                    providers = core.providers,
                    candidateSettings = core.candidateSettings,
                    roleSettings = core.roleSettings,
                    legacySelectedProviderId = core.legacySettings.selectedProviderId,
                    legacySelectedModelId = core.legacySettings.selectedModelId,
                    fallbackSettings = core.fallbackSettings,
                    speechSettings = aux.speechSettings,
                    providerHealth = aux.providerHealth,
                    modelHealth = aux.modelHealth,
                    localModels = aux.localModels,
                    revision = revisionCounter.incrementAndGet(),
                    credentialChecker = credentialChecker,
                )
            }
                .catch { failure ->
                    if (failure is CancellationException || failure is Error) throw failure
                    // Never route requests with stale credential evidence after a source fails.
                    failLoad()
                }
                .collect { projected ->
                    mutableSnapshot.value = projected
                    val nextPrimary = projected.primaryChat
                    if (!hasLoadedOnce) {
                        hasLoadedOnce = true
                        lastPrimary = nextPrimary
                    } else if (primaryKey(lastPrimary) != primaryKey(nextPrimary)) {
                        val previous = lastPrimary
                        lastPrimary = nextPrimary
                        val change = PrimaryModelChange(
                            previous = previous,
                            current = nextPrimary,
                            isLocalBuiltIn = LocalEngineKind.isBuiltInLocalProviderId(nextPrimary?.providerId),
                        )
                        try {
                            onPrimaryChanged(change)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            AndroidAgentLogger.warn("Primary model observer failed (${failure.javaClass.simpleName})")
                        }
                    }
                }
        }
        collectorJob = next
        next.invokeOnCompletion {
            synchronized(this) {
                if (collectorJob === next && mutableSnapshot.value.loadState == CatalogLoadState.LOADING) failLoad()
            }
        }
        next.start()
    }

    private fun failLoad() {
        mutableSnapshot.value = ModelCatalogSnapshot(
            loadState = CatalogLoadState.FAILED, revision = revisionCounter.incrementAndGet(),
        )
    }

    /** Recreates a terminal collector after a source failure or early completion. */
    fun retryLoad() {
        synchronized(this) {
            if (mutableSnapshot.value.loadState == CatalogLoadState.LOADED) return
            if (collectorJob?.isActive == true && mutableSnapshot.value.loadState == CatalogLoadState.LOADING) return
            collectorJob?.cancel()
            mutableSnapshot.value = ModelCatalogSnapshot(revision = revisionCounter.incrementAndGet())
            startCollector()
        }
    }

    fun close() {
        collectorJob?.cancel()
    }

    suspend fun ensureLoaded(): ModelCatalogSnapshot {
        val current = mutableSnapshot.value
        if (current.loadState != CatalogLoadState.LOADING) return current
        writer.ensureDefaults()
        return mutableSnapshot.first { it.loadState != CatalogLoadState.LOADING }
    }

    suspend fun selectPrimary(providerId: String, modelId: String): Boolean = mutationMutex.withLock {
        val promoted = writer.promoteGlobalModel(providerId, modelId)
        if (promoted) {
            writer.syncRemotePreferences()
        }
        promoted
    }

    suspend fun selectProvider(providerId: String): Boolean = mutationMutex.withLock {
        val snap = mutableSnapshot.value
        val provider = snap.providerById(providerId)?.takeIf { it.isEnabled && snap.isCredentialReady(it.id) }
            ?: return@withLock false
        val currentForProvider = snap.primaryChat?.takeIf { it.providerId == providerId }?.model
            ?.takeIf { provider.chatSelectionIssue(it) == null }
        val model = currentForProvider
            ?: provider.selectedOrFirstModel(null)?.takeIf { provider.chatSelectionIssue(it) == null }
            ?: return@withLock false
        val promoted = writer.promoteGlobalModel(provider.id, model.id)
        if (promoted) {
            writer.syncRemotePreferences()
        }
        promoted
    }

    suspend fun updateFallbackChain(candidates: List<ModelCandidateBinding>) = mutationMutex.withLock {
        val normalized = ModelCandidateSettings(candidates = candidates, globalOrder = true).normalized()
        writer.setGlobalOrder(normalized)
        writer.syncRemotePreferences()
    }

    suspend fun updateRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) = mutationMutex.withLock {
        writer.setRoleBinding(keyPrefix, binding)
    }

    suspend fun updateVisionFallback(binding: ModelRoleBinding?) = mutationMutex.withLock {
        writer.setRoleBinding("visionFallback", binding)
    }

    suspend fun updateLocalVoiceModel(recordId: String?) = mutationMutex.withLock {
        writer.setLocalVoiceModelId(recordId?.trim()?.takeIf(String::isNotEmpty))
    }

    suspend fun updateFloatingAssistantEffort(effort: ReasoningEffort?) = mutationMutex.withLock {
        writer.setFloatingAssistantEffort(effort)
    }

    suspend fun updateRoleSettings(settings: ModelRoleSettings) = mutationMutex.withLock {
        writer.setRoleSettings(settings.normalized())
    }

    suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String> = catalog.models.mapTo(mutableSetOf()) { it.modelId },
    ): RemoteModelSyncResult = mutationMutex.withLock {
        val result = writer.syncRemoteCatalog(catalog, adoptedModelIds)
        if (result.applied) {
            writer.repairSelection()
            writer.syncRemotePreferences()
        }
        result
    }

    suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int = mutationMutex.withLock {
        val count = writer.addDiscoveredCatalog(catalog)
        if (count > 0) {
            writer.repairSelection()
            writer.syncRemotePreferences()
        }
        count
    }

    suspend fun deleteProvider(providerId: String) = mutationMutex.withLock {
        val filtered = pruneGlobalOrderLocked(removedProviderId = providerId, removedModelIds = emptySet())
        writer.deleteProvider(providerId)
        realignSelectionAfterRemovalLocked(filtered, removedProviderId = providerId, removedModelIds = emptySet())
    }

    suspend fun resetBuiltIn(providerId: String) = mutationMutex.withLock {
        writer.resetBuiltIn(providerId)
        writer.repairSelection()
        writer.syncRemotePreferences()
    }

    suspend fun deleteModel(providerId: String, modelId: String) = mutationMutex.withLock {
        val filtered = pruneGlobalOrderLocked(removedProviderId = providerId, removedModelIds = setOf(modelId))
        writer.deleteModel(providerId, modelId)
        realignSelectionAfterRemovalLocked(filtered, removedProviderId = providerId, removedModelIds = setOf(modelId))
    }

    suspend fun deleteModels(providerId: String, modelIds: Set<String>) = mutationMutex.withLock {
        if (modelIds.isEmpty()) return@withLock
        val filtered = pruneGlobalOrderLocked(removedProviderId = providerId, removedModelIds = modelIds)
        writer.deleteModels(providerId, modelIds)
        realignSelectionAfterRemovalLocked(filtered, removedProviderId = providerId, removedModelIds = modelIds)
    }

    private suspend fun pruneGlobalOrderLocked(
        removedProviderId: String,
        removedModelIds: Set<String>,
    ): List<ModelCandidateBinding> {
        val currentOrder = mutableSnapshot.value.candidateSettings
        val filtered = currentOrder.candidates.filterNot { binding ->
            if (removedModelIds.isEmpty()) binding.providerId == removedProviderId
            else binding.providerId == removedProviderId && binding.modelId in removedModelIds
        }
        if (filtered != currentOrder.candidates) {
            writer.setGlobalOrder(currentOrder.copy(candidates = filtered, globalOrder = true).normalized())
        }
        return filtered
    }

    private suspend fun realignSelectionAfterRemovalLocked(
        filtered: List<ModelCandidateBinding>,
        removedProviderId: String,
        removedModelIds: Set<String>,
    ) {
        val snap = mutableSnapshot.value
        val repaired = writer.repairSelection()
        val usableHead = filtered.firstNotNullOfOrNull { binding ->
            if (!binding.enabled) return@firstNotNullOfOrNull null
            if (binding.providerId == removedProviderId) {
                if (removedModelIds.isEmpty() || binding.modelId in removedModelIds) {
                    return@firstNotNullOfOrNull null
                }
                val candidateModel = snap.providers
                    .firstOrNull { it.id == removedProviderId }
                    ?.models
                    ?.firstOrNull { it.id == binding.modelId }
                if (candidateModel != null && candidateModel.modelId in removedModelIds) {
                    return@firstNotNullOfOrNull null
                }
            }
            ModelRoleRouter.findUsableChatModel(
                providers = snap.providers,
                modelId = binding.modelId,
                providerId = binding.providerId,
                credentialReady = snap.credentialReady,
            )?.let { it.providerId to it.modelId }
        }
        when {
            usableHead != null -> writer.setLegacySelection(usableHead.first, usableHead.second)
            repaired.selectedProviderId != null && repaired.selectedModelId != null ->
                writer.setLegacySelection(repaired.selectedProviderId, repaired.selectedModelId)
            else -> writer.setLegacySelection(null, null)
        }
        writer.syncRemotePreferences()
    }

    fun resolveRole(
        role: ModelRole,
        request: ModelRoleRouteRequest = ModelRoleRouteRequest(role = role),
    ): ModelRoleResolution {
        val snap = mutableSnapshot.value
        return ModelRoleRouter.resolveRoute(
            table = snap.routingTable,
            providers = snap.providers,
            roleSettings = snap.roleSettings,
            request = request.copy(role = role),
            buildConfig = configBuilder,
            credentialReady = snap.credentialReady,
        )
    }

    fun resolveRuntimeConfig(modelId: String? = null): ModelConfig? {
        val snap = mutableSnapshot.value
        if (!modelId.isNullOrBlank()) {
            ModelRoleRouter.findUsableChatModel(
                providers = snap.providers,
                modelId = modelId,
                credentialReady = snap.credentialReady,
            )?.let { return configBuilder(it.provider, it.model) }
        }
        val primary = snap.primaryChat ?: return null
        return configBuilder(primary.provider, primary.model)
            .copy(fromGlobalModelOrder = primary.fromGlobalOrder)
    }

    fun resolveBackgroundLightConfig(
        subtask: BackgroundLightSubtask = BackgroundLightSubtask.GENERAL,
        fallback: ModelConfig? = null,
        scopedCompactionBinding: ModelRoleBinding? = null,
    ): ModelConfig? {
        val snap = mutableSnapshot.value
        val resolved = ModelRoleRouter.resolveBackgroundLight(
            providers = snap.providers,
            roleSettings = snap.roleSettings,
            primary = snap.primaryChat,
            subtask = subtask,
            scopedCompactionBinding = scopedCompactionBinding,
            credentialReady = snap.credentialReady,
        )
        return resolved?.let { configBuilder(it.provider, it.model) }
            ?: fallback.takeIf { ModelRoleRouter.inheritsPrimary(snap.roleSettings, subtask, scopedCompactionBinding) }
            ?: ModelRoleRouter.resolveBackgroundPool(
                snap.providers, snap.candidateSettings, snap.fallbackSettings, snap.credentialReady,
            )?.let { configBuilder(it.provider, it.model) }
    }

    fun resolveChatRoute(
        primary: ModelConfig,
        primaryModelId: String,
        requirements: ModelCandidateRouteRequest,
        pinned: Boolean = true,
        contextWindowLimit: Int? = null,
    ): ModelCandidateRouteDecision {
        val snap = mutableSnapshot.value
        val primaryOption = ModelCandidateRouteOption(
            providerId = primary.providerId,
            modelId = primaryModelId.ifBlank {
                snap.providers.firstOrNull { it.id == primary.providerId }?.models
                    ?.firstOrNull { it.modelId == primary.model }?.id ?: primary.model
            },
            config = primary.copy(fromGlobalModelOrder = !pinned),
            source = ModelCandidateSource.PRIMARY,
            authorized = true,
        )
        val visionOption = if (requirements.requiredVision && snap.roleSettings.visionFallbackModelId != null) {
            ModelRoleRouter.findUsableChatModel(
                providers = snap.providers,
                modelId = snap.roleSettings.visionFallbackModelId,
                providerId = snap.roleSettings.visionFallbackProviderId,
                credentialReady = snap.credentialReady,
            )?.let { target ->
                ModelCandidateRouteOption(
                    providerId = target.providerId,
                    modelId = target.modelId,
                    config = inheritChatSwitches(primary, configBuilder(target.provider, target.model)),
                    source = ModelCandidateSource.FALLBACK,
                    authorized = true,
                )
            }
        } else null
        val chainOptions = snap.fallbackChain.map { entry ->
            ModelCandidateRouteOption(
                providerId = entry.binding.providerId,
                modelId = entry.binding.modelId,
                config = entry.target?.let {
                    inheritChatSwitches(primary, configBuilder(it.provider, it.model)).copy(fromGlobalModelOrder = true)
                },
                source = ModelCandidateSource.USER_CANDIDATE,
                authorized = entry.eligible,
                enabled = entry.binding.enabled,
                requiredTools = entry.binding.requiredTools,
                requiredVision = entry.binding.requiredVision,
                minimumContextWindow = entry.binding.minimumContextWindow,
            )
        }
        val ordered = buildList {
            add(primaryOption)
            visionOption?.let(::add)
            addAll(chainOptions)
        }.map { option ->
            val config = option.config
            if (config != null && contextWindowLimit != null) {
                option.copy(
                    config = config.copy(
                        contextWindow = ConversationContextWindowPolicy.effective(config.knownContextWindow, contextWindowLimit),
                    ),
                )
            } else option
        }
        return ModelCandidateSelector.selectInOrder(ordered, requirements)
    }

    fun resolveFallbackChain(
        primary: ModelConfig,
        requirements: ModelCandidateRouteRequest,
        group: io.github.mangi.nexo.data.model.ModelPool? = null,
    ): List<ModelConfig> {
        val snap = mutableSnapshot.value
        val provider = snap.providerById(primary.providerId)
        val matchedModel = provider?.models?.firstOrNull { it.modelId == primary.model }
        val exclude = if (provider != null && matchedModel != null) {
            ResolvedModelTarget(provider, matchedModel, source = "primary", fromGlobalOrder = primary.fromGlobalModelOrder)
        } else null
        val pool = group?.let(snap.fallbackSettings::pool)
        val table = if (pool == null) snap.routingTable else ModelRoleRouter.buildRoutingTable(
            snap.providers, ModelCandidateSettings(globalOrder = true, candidates = pool),
            snap.roleSettings, credentialReady = snap.credentialReady,
        )
        return ModelRoleRouter.filterFallbackChain(
            table = table,
            exclude = exclude,
            afterGlobalHead = group == null && primary.fromGlobalModelOrder,
            request = requirements,
            buildConfig = { p, m -> inheritChatSwitches(primary, configBuilder(p, m)).copy(fromGlobalModelOrder = true) },
        ).map { target ->
            inheritChatSwitches(primary, configBuilder(target.provider, target.model)).copy(fromGlobalModelOrder = true)
        }
    }

    private fun inheritChatSwitches(
        primary: ModelConfig,
        base: ModelConfig,
    ): ModelConfig {
        val effort = base.reasoningCapabilities?.normalize(primary.effectiveReasoningEffort)
            ?: base.effectiveReasoningEffort
        return base.copy(
            terminalTools = primary.terminalTools,
            browserTools = primary.browserTools,
            deviceDirectTools = primary.deviceDirectTools,
            deviceSensitiveReadTools = primary.deviceSensitiveReadTools,
            deviceSensitiveActionTools = primary.deviceSensitiveActionTools,
            subagentTools = primary.subagentTools,
            thinkingEnabled = effort.enablesReasoning,
            reasoningEffort = effort,
            autoCompactionEnabled = primary.autoCompactionEnabled,
        )
    }

    private fun primaryKey(target: ResolvedModelTarget?): Pair<String, String>? =
        target?.let { it.providerId to it.modelId }
}
