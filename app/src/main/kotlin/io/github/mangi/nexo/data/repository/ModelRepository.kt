package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.datastore.SettingsDataStore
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

internal object ModelRepository {
    /** Curated published presets are opt-in for separately added compatible accounts. */
    suspend fun addBailianMediaPresets(providerId: String): Int = withContext(Dispatchers.IO) {
        ProviderRepository.mutationMutex.withLock {
            val provider = requireNotNull(ProviderRepository.providerById(providerId)) { "服务商已不存在" }
            val presets = io.github.mangi.nexo.data.provider.OfficialModelCatalog.missingBailianMediaModels(provider)
            if (presets.isNotEmpty()) ProviderRepository.replaceModels(providerId, provider.models + presets)
            presets.size
        }
    }

    /** Automatic discovery only adds previously unknown models; existing user settings stay intact. */
    suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int = withContext(Dispatchers.IO) {
        val additions = ProviderRepository.mutationMutex.withLock {
            val provider = requireNotNull(ProviderRepository.providerById(catalog.connection.id))
            require(provider.authMode == ProviderAuthModes.API_KEY && catalog.matches(provider)) { "服务商连接已变更" }
            val existing = provider.models.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
            val next = catalog.models.asSequence().filter { it.modelId.isNotBlank() }
                .filter { existing.add(it.modelId.normalizedModelId()) }.take(500)
                .mapIndexed { index, model -> model.withNewChatDefaults().copy(id = model.id.ifBlank(::newId), isBuiltIn = false,
                    source = if (catalog.publishedPresets) ModelSource.CATALOG else ModelSource.REMOTE,
                    contextWindowOverride = null, sortOrder = provider.models.size + index) }.toList()
            if (next.isNotEmpty()) ProviderRepository.replaceModels(provider.id, provider.models + next)
            next
        }
        if (additions.isNotEmpty()) {
            ProviderRepository.repairSelection()
            autoEnableConnectedMediaDefaults(catalog.connection.id, additions)
        }
        additions.size
    }
    fun modelsByProviderFlow(providerId: String): Flow<List<Model>> =
        allModelsByProviderFlow(providerId).map { models ->
            models.filter { it.isEnabled }.sortedBy { it.sortOrder }
        }

    fun allModelsByProviderFlow(providerId: String): Flow<List<Model>> =
        ProviderRepository.providersFlow().map { providers ->
            providers.firstOrNull { it.id == providerId }
                ?.models
                ?.sortedBy { it.sortOrder }
                .orEmpty()
        }

    suspend fun modelsByProvider(providerId: String): List<Model> =
        ProviderRepository.providerById(providerId)
            ?.models
            ?.sortedBy { it.sortOrder }
            .orEmpty()

    suspend fun saveModel(providerId: String, draft: Model): Model {
        var shouldRepair = false
        val saved = ProviderRepository.mutationMutex.withLock {
            val models = currentModels(providerId)
            val modelId = draft.modelId.trim()
            val displayName = draft.displayName.trim()
            require(modelId.isNotEmpty()) { "Model ID 不能为空" }
            require(displayName.isNotEmpty()) { "展示名称不能为空" }
            require(draft.contextWindowOverride == null || draft.contextWindowOverride > 0) {
                "上下文长度必须是正整数"
            }
            require(
                models.none { existing ->
                    existing.id != draft.id && existing.modelId.trim().equals(modelId, ignoreCase = true)
                }
            ) { "Model ID 已存在" }

            val existing = models.firstOrNull { it.id == draft.id }
            val result = if (existing == null) {
                val provider = ProviderRepository.providerById(providerId)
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
                    createdAt = existing.createdAt,
                )
            }
            ProviderRepository.replaceModels(
                providerId,
                models.filterNot { it.id == result.id } + result,
            )
            if (existing != null && existing.copy(displayName = result.displayName) != result) {
                withContext(Dispatchers.IO) {
                    ProviderConnectionHealthStore.clearModel(SettingsDataStore.applicationContext(), providerId, result.id)
                }
            }
            shouldRepair = (existing == null && result.isEnabled) ||
                (existing != null && existing.isEnabled != result.isEnabled)
            result
        }
        if (shouldRepair) ProviderRepository.repairSelection()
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
        runCatching {
            io.github.mangi.nexo.data.datastore.SettingsDataStore.updateCloudToolsSettings { current ->
                var next = current.copy(enabled = true)
                if (firstVideo != null && next.defaultVideoGeneration == null) {
                    next = next.copy(defaultVideoGeneration = io.github.mangi.nexo.data.model.VideoModelBinding(providerId, firstVideo.id))
                }
                if (firstMusic != null && next.defaultMusicGeneration == null) {
                    next = next.copy(defaultMusicGeneration = io.github.mangi.nexo.data.model.ImageModelBinding(providerId, firstMusic.id))
                }
                next
            }
        }
    }

    suspend fun deleteModel(providerId: String, modelId: String) {
        val removedIds = mutableSetOf<String>()
        ProviderRepository.mutationMutex.withLock {
            val existing = currentModels(providerId)
            val key = modelId.trim()
            val byId = existing.filter { it.id == key }
            val targets = if (byId.isNotEmpty()) {
                byId
            } else {
                existing.filter { it.modelId.equals(key, ignoreCase = true) }
            }
            targets.forEach { removedIds += it.id }
            if (removedIds.isNotEmpty()) {
                ProviderRepository.replaceModels(
                    providerId,
                    existing.filterNot { it.id in removedIds },
                )
            }
        }
        if (removedIds.isNotEmpty()) {
            pruneRemovedModelBindings(providerId, removedIds)
        }
        ProviderRepository.repairSelection()
    }

    suspend fun deleteModels(providerId: String, modelIds: Set<String>) {
        if (modelIds.isEmpty()) return
        val normalizedKeys = modelIds.mapTo(mutableSetOf()) { it.trim().lowercase() }
        val removedIds = mutableSetOf<String>()
        ProviderRepository.mutationMutex.withLock {
            val existing = currentModels(providerId)
            val targets = existing.filter { m ->
                m.id in modelIds || m.modelId.trim().lowercase() in normalizedKeys
            }
            targets.forEach { removedIds += it.id }
            if (removedIds.isNotEmpty()) {
                ProviderRepository.replaceModels(
                    providerId,
                    existing.filterNot { it.id in removedIds },
                )
            }
        }
        if (removedIds.isNotEmpty()) {
            pruneRemovedModelBindings(providerId, removedIds)
        }
        ProviderRepository.repairSelection()
    }

    private suspend fun pruneRemovedModelBindings(providerId: String, removedModelIds: Set<String>) {
        runCatching {
            val current = io.github.mangi.nexo.data.datastore.SettingsDataStore.modelCandidateSettings()
            val filtered = current.candidates.filterNot { it.providerId == providerId && it.modelId in removedModelIds }
            if (filtered != current.candidates) {
                io.github.mangi.nexo.data.datastore.SettingsDataStore.setModelCandidateSettings(
                    current.copy(candidates = filtered).normalized(),
                )
            }
        }
        runCatching {
            val r = io.github.mangi.nexo.data.datastore.SettingsDataStore.modelRoleSettings()
            fun dropIfRemoved(modelId: String?, pid: String?): Boolean =
                modelId != null && modelId in removedModelIds && (pid == null || pid == providerId)
            val cleaned = r.copy(
                auxiliaryModelId = r.auxiliaryModelId.takeUnless { dropIfRemoved(it, r.auxiliaryProviderId) },
                auxiliaryProviderId = r.auxiliaryProviderId.takeUnless { dropIfRemoved(r.auxiliaryModelId, it) },
                compactionModelId = r.compactionModelId.takeUnless { dropIfRemoved(it, r.compactionProviderId) },
                compactionProviderId = r.compactionProviderId.takeUnless { dropIfRemoved(r.compactionModelId, it) },
                memoryModelId = r.memoryModelId.takeUnless { dropIfRemoved(it, r.memoryProviderId) },
                memoryProviderId = r.memoryProviderId.takeUnless { dropIfRemoved(r.memoryModelId, it) },
                learningModelId = r.learningModelId.takeUnless { dropIfRemoved(it, r.learningProviderId) },
                learningProviderId = r.learningProviderId.takeUnless { dropIfRemoved(r.learningModelId, it) },
                transcriptModelId = r.transcriptModelId.takeUnless { dropIfRemoved(it, r.transcriptProviderId) },
                transcriptProviderId = r.transcriptProviderId.takeUnless { dropIfRemoved(r.transcriptModelId, it) },
                promptOptimizationModelId = r.promptOptimizationModelId.takeUnless { dropIfRemoved(it, r.promptOptimizationProviderId) },
                promptOptimizationProviderId = r.promptOptimizationProviderId.takeUnless { dropIfRemoved(r.promptOptimizationModelId, it) },
                notebookModelId = r.notebookModelId.takeUnless { dropIfRemoved(it, r.notebookProviderId) },
                notebookProviderId = r.notebookProviderId.takeUnless { dropIfRemoved(r.notebookModelId, it) },
                appManagerModelId = r.appManagerModelId.takeUnless { dropIfRemoved(it, r.appManagerProviderId) },
                appManagerProviderId = r.appManagerProviderId.takeUnless { dropIfRemoved(r.appManagerModelId, it) },
                floatingAssistantModelId = r.floatingAssistantModelId.takeUnless { dropIfRemoved(it, r.floatingAssistantProviderId) },
                floatingAssistantProviderId = r.floatingAssistantProviderId.takeUnless { dropIfRemoved(r.floatingAssistantModelId, it) },
                visionFallbackModelId = r.visionFallbackModelId.takeUnless { dropIfRemoved(it, r.visionFallbackProviderId) },
                visionFallbackProviderId = r.visionFallbackProviderId.takeUnless { dropIfRemoved(r.visionFallbackModelId, it) },
            ).normalized()
            if (cleaned != r) {
                io.github.mangi.nexo.data.datastore.SettingsDataStore.setModelRoleSettings(cleaned)
            }
        }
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
        val result = ProviderRepository.mutationMutex.withLock {
            val provider = requireNotNull(ProviderRepository.providerById(providerId)) { "Provider 不存在" }
            require(provider.authMode == ProviderAuthModes.API_KEY) { "账号模型目录必须绑定当前登录状态，请重新拉取" }
            applyRemoteModels(provider, fetched, adoptedModelIds)
        }
        if (result.applied) ProviderRepository.repairSelection()
        return result
    }

    suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String> = catalog.models.mapTo(mutableSetOf()) { it.modelId },
    ): RemoteModelSyncResult = withContext(Dispatchers.IO) {
        val result = ProviderRepository.mutationMutex.withLock {
            val provider = requireNotNull(ProviderRepository.providerById(catalog.connection.id)) { "Provider 不存在" }
            require(catalog.matches(provider)) { "服务商连接已变更，请重新拉取模型" }
            val binding = catalog.accountBinding
            if (ProviderAuthModes.isOAuth(provider.authMode)) {
                if (binding == null || binding.providerId != provider.id || binding.authMode != provider.authMode ||
                    !ProviderCredentialRepository.isCurrent(binding)
                ) throw ProviderAuthException("oauth_session_changed", "登录状态已变更，请重新拉取模型")
            } else {
                require(binding == null) { "API Key 模型目录不能携带账号绑定" }
            }
            applyRemoteModels(provider, catalog.models, adoptedModelIds, publishedPresets = catalog.publishedPresets)
        }
        if (result.applied) ProviderRepository.repairSelection()
        result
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
        if (merged.result.applied) ProviderRepository.replaceModels(provider.id, merged.models)
        return merged.result
    }

    suspend fun reorderModels(providerId: String, ids: List<String>) {
        ProviderRepository.mutationMutex.withLock {
            val models = currentModels(providerId)
            val byId = models.associateBy { it.id }
            val orderedIds = ids.toSet()
            val reordered = ids.mapNotNull { byId[it] } + models.filterNot { it.id in orderedIds }
            ProviderRepository.replaceModels(
                providerId,
                reordered.mapIndexed { index, model -> model.copy(sortOrder = index) },
            )
        }
    }

    fun newId(): String = UUID.randomUUID().toString()

    private suspend fun currentModels(providerId: String): List<Model> =
        requireNotNull(ProviderRepository.providerById(providerId)) { "Provider 不存在" }
            .models
            .sortedBy { it.sortOrder }
}

internal data class RemoteModelSyncResult(
    val applied: Boolean,
    val fetchedCount: Int = 0,
    val addedCount: Int = 0,
    val removedCount: Int = 0,
)
