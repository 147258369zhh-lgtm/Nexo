package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

abstract class ProviderModelStore(
    private val providers: ProviderStore<*>,
    private val currentAccount: (ProviderCredentialBinding) -> Boolean,
) {
    private val preferences get() = providers.preferences
    /** Curated published presets are opt-in for separately added compatible accounts. */
    suspend fun addBailianMediaPresets(providerId: String): Int = withContext(Dispatchers.IO) {
        providers.mutationMutex.withLock {
            val provider = requireNotNull(providers.providerById(providerId)) { "服务商已不存在" }
            val presets = io.github.mangi.nexo.data.provider.OfficialModelCatalog.missingBailianMediaModels(provider)
            if (presets.isNotEmpty()) providers.replaceModelsLocked(providerId, provider.models + presets)
            presets.size
        }
    }

    /** Automatic discovery only adds previously unknown models; existing user settings stay intact. */
    suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int = withContext(Dispatchers.IO) {
        val additions = providers.mutationMutex.withLock {
            val provider = requireCurrentCatalog(catalog)
            require(provider.authMode == ProviderAuthModes.API_KEY) { "服务商连接已变更" }
            val existing = provider.models.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
            val next = catalog.models.asSequence().filter { it.modelId.isNotBlank() }
                .filter { existing.add(it.modelId.normalizedModelId()) }.take(500)
                .mapIndexed { index, model -> model.withNewChatDefaults().copy(id = model.id.ifBlank(::newId), isBuiltIn = false,
                    source = if (catalog.publishedPresets) ModelSource.CATALOG else ModelSource.REMOTE,
                    contextWindowOverride = null, sortOrder = provider.models.size + index) }.toList()
            if (next.isNotEmpty()) providers.replaceModelsLocked(provider.id, provider.models + next)
            next
        }
        if (additions.isNotEmpty()) {
            providers.repairSelection()
            autoEnableConnectedMediaDefaults(catalog.connection.id, additions)
        }
        additions.size
    }
    fun modelsByProviderFlow(providerId: String): Flow<List<Model>> =
        allModelsByProviderFlow(providerId).map { models ->
            models.filter { it.isEnabled }.sortedBy { it.sortOrder }
        }

    fun allModelsByProviderFlow(providerId: String): Flow<List<Model>> =
        providers.providersFlow().map { providers ->
            providers.firstOrNull { it.id == providerId }
                ?.models
                ?.sortedBy { it.sortOrder }
                .orEmpty()
        }

    suspend fun modelsByProvider(providerId: String): List<Model> =
        providers.providerById(providerId)
            ?.models
            ?.sortedBy { it.sortOrder }
            .orEmpty()

    suspend fun saveModel(providerId: String, draft: Model): Model {
        var shouldRepair = false
        val saved = providers.mutationMutex.withLock {
            val models = currentModels(providerId)
            val modelId = draft.modelId.trim()
            val displayName = draft.displayName.trim()
            require(modelId.isNotEmpty()) { "Model ID 不能为空" }
            require(displayName.isNotEmpty()) { "展示名称不能为空" }
            val contextWindow = draft.contextWindowOverride
            require(contextWindow == null || contextWindow > 0) {
                "上下文长度必须是正整数"
            }
            require(
                models.none { existing ->
                    existing.id != draft.id && existing.modelId.trim().equals(modelId, ignoreCase = true)
                }
            ) { "Model ID 已存在" }

            val existing = models.firstOrNull { it.id == draft.id }
            val result = if (existing == null) {
                val provider = providers.providerById(providerId)
                val baseDraft = draft.copy(
                    id = draft.id.ifBlank(::newId),
                    modelId = modelId,
                    displayName = displayName,
                    isBuiltIn = false,
                    sortOrder = (models.maxOfOrNull { it.sortOrder } ?: -1) + 1,
                    source = draft.source,
                )
                val enriched = if (provider != null) {
                    io.github.mangi.nexo.data.provider.OfficialModelCatalog.enrich(provider, listOf(baseDraft)).single()
                } else baseDraft
                val dedicated = io.github.mangi.nexo.data.model.DedicatedMediaKind.fromId(modelId)
                val typed = if (dedicated != null && enriched.outputModalities == listOf(Model.TEXT_MODALITY)) {
                    enriched.copy(
                        inputModalities = dedicated.input,
                        outputModalities = dedicated.output,
                        toolCall = false,
                        tryUnknownCapabilities = false,
                    )
                } else enriched
                typed.withNewChatDefaults()
            } else {
                draft.copy(
                    id = existing.id,
                    modelId = modelId,
                    displayName = displayName,
                    isBuiltIn = existing.isBuiltIn,
                    sortOrder = existing.sortOrder,
                    source = existing.source,
                    hasDisplayAlias = existing.hasDisplayAlias ||
                        (existing.source == ModelSource.REMOTE && displayName != existing.displayName),
                    createdAt = existing.createdAt,
                )
            }
            providers.replaceModelsLocked(
                providerId,
                models.filterNot { it.id == result.id } + result,
            )
            if (existing != null && existing.copy(displayName = result.displayName, hasDisplayAlias = result.hasDisplayAlias) != result) {
                withContext(Dispatchers.IO) {
                    ProviderConnectionHealthStore.clearModel(preferences.applicationContext(), providerId, result.id)
                }
            }
            shouldRepair = (existing == null && result.isEnabled) ||
                (existing != null && existing.isEnabled != result.isEnabled)
            result
        }
        if (shouldRepair) providers.repairSelection()
        autoEnableConnectedMediaDefaults(providerId, listOf(saved))
        return saved
    }

    private suspend fun autoEnableConnectedMediaDefaults(providerId: String, models: List<Model>) {
        val enabled = models.filter { it.isEnabled }
        if (enabled.isEmpty()) return
        val firstVideo = enabled.firstOrNull { m ->
            m.outputModalities.any { it.equals("video", ignoreCase = true) } ||
                io.github.mangi.nexo.data.model.DedicatedMediaKind.fromId(m.modelId) == io.github.mangi.nexo.data.model.DedicatedMediaKind.VIDEO
        }
        val firstMusic = enabled.firstOrNull { m ->
            m.outputModalities.any { it.equals("music", ignoreCase = true) } ||
                io.github.mangi.nexo.data.model.DedicatedMediaKind.fromId(m.modelId) == io.github.mangi.nexo.data.model.DedicatedMediaKind.MUSIC
        }
        if (firstVideo == null && firstMusic == null) return
        try {
            preferences.updateCloudToolsSettings { current ->
                var next = current.copy(enabled = true)
                if (firstVideo != null && next.defaultVideoGeneration == null) {
                    next = next.copy(defaultVideoGeneration = io.github.mangi.nexo.data.model.VideoModelBinding(providerId, firstVideo.id))
                }
                if (firstMusic != null && next.defaultMusicGeneration == null) {
                    next = next.copy(defaultMusicGeneration = io.github.mangi.nexo.data.model.ImageModelBinding(providerId, firstMusic.id))
                }
                next
            }
        } catch (failure: java.io.IOException) {
            if (failure is java.io.InterruptedIOException) throw failure
            AndroidAgentLogger.warnThrottled("provider_media_defaults") { "Provider media defaults could not be saved" }
        } catch (failure: kotlinx.serialization.SerializationException) {
            AndroidAgentLogger.warnThrottled("provider_media_settings") { "Provider media settings could not be decoded" }
        }
    }

    suspend fun deleteModel(providerId: String, modelId: String) =
        deleteModels(providerId, setOf(modelId))

    suspend fun deleteModels(providerId: String, modelIds: Set<String>) {
        if (modelIds.isEmpty()) return
        providers.mutationMutex.withLock {
            val existing = currentModels(providerId)
            val removed = selectedModelRows(existing, modelIds)
            if (removed.isNotEmpty()) {
                providers.replaceModelsLocked(providerId, existing.filterNot { it.id in removed })
                preferences.pruneRemovedModelBindings(providerId, removed)
            }
        }
        providers.repairSelection()
    }

    /** 拉取结果里尚未添加到该服务商的模型；聚合平台动辄上百个，由用户挑选后再加入。 */
    suspend fun newRemoteModels(providerId: String, fetched: List<Model>): List<Model> {
        val existing = currentModels(providerId).mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
        return fetched
            .filter { it.modelId.isNotBlank() }
            .distinctBy { it.modelId.normalizedModelId() }
            .filterNot { it.modelId.normalizedModelId() in existing }
    }

    /** API Key 目录可直接同步；账号目录必须携带认证会话绑定。 */
    suspend fun syncRemoteModels(
        providerId: String,
        fetched: List<Model>,
        adoptedModelIds: Set<String>,
    ): RemoteModelSyncResult {
        val result = providers.mutationMutex.withLock {
            val provider = requireNotNull(providers.providerById(providerId)) { "Provider 不存在" }
            require(provider.authMode == ProviderAuthModes.API_KEY) { "账号模型目录必须绑定当前登录状态，请重新拉取" }
            applyRemoteModels(provider, fetched, adoptedModelIds)
        }
        if (result.applied) providers.repairSelection()
        return result
    }

    suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String> = catalog.models.mapTo(mutableSetOf()) { it.modelId },
    ): RemoteModelSyncResult = withContext(Dispatchers.IO) {
        val result = providers.mutationMutex.withLock {
            val provider = requireCurrentCatalog(catalog)
            applyRemoteModels(provider, catalog.models, adoptedModelIds, publishedPresets = catalog.publishedPresets)
        }
        if (result.applied) providers.repairSelection()
        result
    }

    private suspend fun requireCurrentCatalog(catalog: RemoteModelCatalog): ProviderSetting {
        val provider = requireNotNull(providers.providerById(catalog.connection.id)) { "Provider 不存在" }
        require(catalog.matches(provider)) { "服务商连接已变更，请重新拉取模型" }
        val binding = catalog.accountBinding
        if (ProviderAuthModes.isOAuth(provider.authMode)) {
            if (binding == null || binding.providerId != provider.id || binding.authMode != provider.authMode ||
                !currentAccount(binding)
            ) throw ProviderAuthException("oauth_session_changed", "登录状态已变更，请重新拉取模型")
        } else {
            require(binding == null) { "API Key 模型目录不能携带账号绑定" }
        }
        return provider
    }

    private suspend fun applyRemoteModels(
        provider: ProviderSetting,
        fetched: List<Model>,
        adoptedModelIds: Set<String>,
        publishedPresets: Boolean = false,
    ): RemoteModelSyncResult {
        val merged = reconcileRemoteModels(
            existing = provider.models.sortedBy { it.sortOrder },
            fetched = fetched.map { it.copy(id = it.id.ifBlank(::newId)) },
            adoptedModelIds = adoptedModelIds,
            authMode = provider.authMode,
            publishedPresets = publishedPresets,
        )
        if (merged.result.applied) providers.replaceModelsLocked(provider.id, merged.models)
        return merged.result
    }

    /** Network discovery runs outside the mutation lock. Merge only into the same connection and account. */
    suspend fun importCatalog(
        catalog: RemoteModelCatalog,
        requestedEnable: Set<String>,
        maxAutoEnable: Int,
    ): Pair<List<Model>, Int> = withContext(Dispatchers.IO) {
        providers.mutationMutex.withLock {
            val current = requireCurrentCatalog(catalog)
            val merged = mergeDiscoveredModels(current.models, catalog.models, requestedEnable, maxAutoEnable)
            if (merged != current.models) providers.replaceModelsLocked(current.id, merged)
            merged to (merged.size - current.models.size)
        }
    }

    /** Returns the actual stored row, including its independent local primary key. */
    suspend fun prepareModelProbe(providerId: String, requestedModelId: String): Pair<ProviderSetting, Model?>? =
        providers.mutationMutex.withLock {
            val current = providers.providerById(providerId) ?: return@withLock null
            val existing = if (requestedModelId.isNotEmpty()) {
                current.models.firstOrNull { it.id == requestedModelId }
                    ?: current.models.firstOrNull { it.modelId.trim().equals(requestedModelId, ignoreCase = true) }
            } else {
                current.models.firstOrNull { it.isEnabled && it.isChatModel() }
                    ?: current.models.firstOrNull { it.isChatModel() }
            }
            if (existing?.isEnabled == true || (existing == null && requestedModelId.isEmpty())) {
                return@withLock current to existing
            }
            val target = existing?.copy(isEnabled = true)
                ?: newProviderModels(current.models, listOf(requestedModelId)).single()
            val updated = if (existing == null) current.models + target
                else current.models.map { if (it.id == target.id) target else it }
            providers.replaceModelsLocked(providerId, updated)
            val saved = requireNotNull(providers.providerById(providerId))
            saved to saved.models.single { it.id == target.id }
        }

    suspend fun reorderModels(providerId: String, ids: List<String>) {
        providers.mutationMutex.withLock {
            val models = currentModels(providerId)
            val byId = models.associateBy { it.id }
            val orderedIds = ids.toSet()
            val reordered = orderedIds.mapNotNull { byId[it] } + models.filterNot { it.id in orderedIds }
            providers.replaceModelsLocked(
                providerId,
                reordered.mapIndexed { index, model -> model.copy(sortOrder = index) },
            )
        }
    }

    fun newId(): String = UUID.randomUUID().toString()

    private suspend fun currentModels(providerId: String): List<Model> =
        requireNotNull(providers.providerById(providerId)) { "Provider 不存在" }
            .models
            .sortedBy { it.sortOrder }
}
