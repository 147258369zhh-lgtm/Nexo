package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.catalogAcceptsChat

data class RemoteModelSyncResult(
    val applied: Boolean,
    val fetchedCount: Int = 0,
    val addedCount: Int = 0,
    val removedCount: Int = 0,
)

data class RemoteModelReconciliation(
    val models: List<Model>,
    val result: RemoteModelSyncResult,
)

/** 同一模型保留本地身份与用户覆盖；账号目录可删除旧自动目录，手工配置始终保留。 */
fun reconcileRemoteModels(
    existing: List<Model>,
    fetched: List<Model>,
    adoptedModelIds: Set<String>,
    authMode: String,
    publishedPresets: Boolean = false,
): RemoteModelReconciliation {
    val accountCatalog = ProviderAuthModes.isOAuth(authMode)
    val adopted = adoptedModelIds.mapTo(mutableSetOf()) { it.normalizedModelId() }
    val remoteByKey = fetched.asSequence()
        .filter { it.modelId.isNotBlank() }
        .distinctBy { it.modelId.normalizedModelId() }
        .associateBy { it.modelId.normalizedModelId() }
    if (remoteByKey.isEmpty() && !accountCatalog) {
        return RemoteModelReconciliation(existing, RemoteModelSyncResult(applied = false))
    }
    if (publishedPresets) {
        val known = existing.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
        val additions = remoteByKey.filterKeys { it in adopted && it !in known }.values
        val lastOrder = existing.maxOfOrNull { it.sortOrder } ?: -1
        val merged = existing + additions.mapIndexed { index, model ->
            require(model.id.isNotBlank()) { "预设模型缺少本地标识" }
            model.copy(isBuiltIn = false, sortOrder = lastOrder + index + 1, source = ModelSource.CATALOG)
        }
        return RemoteModelReconciliation(merged, RemoteModelSyncResult(
            applied = true, fetchedCount = remoteByKey.size, addedCount = additions.size,
        ))
    }
    val consumed = mutableSetOf<String>()
    val merged = buildList {
        existing.forEach { stored ->
            val key = stored.modelId.normalizedModelId()
            val remote = remoteByKey[key]
            when {
                remote != null -> {
                    consumed += key
                    val configuredWindow = stored.contextWindowOverride
                    val remoteDisplayName = remote.displayName.trim().ifBlank { remote.modelId.trim() }
                    val storedDisplayName = stored.displayName.trim()
                    val preserveStoredDisplayName = storedDisplayName.isNotBlank() && (
                        stored.source == ModelSource.MANUAL ||
                            (!storedDisplayName.equals(stored.modelId.trim(), ignoreCase = true) &&
                                !storedDisplayName.equals(remoteDisplayName, ignoreCase = true))
                    )
                    add(remote.copy(
                        id = stored.id,
                        modelId = remote.modelId.trim(),
                        displayName = if (preserveStoredDisplayName) storedDisplayName else remoteDisplayName,
                        isEnabled = stored.isEnabled,
                        isBuiltIn = stored.isBuiltIn || remote.isBuiltIn,
                        customHeaders = stored.customHeaders,
                        customBody = stored.customBody,
                        inputModalities = if (stored.source == ModelSource.MANUAL) stored.inputModalities
                            else remote.inputModalities,
                        // Manual output capabilities are explicitly configured by the user;
                        // many /models endpoints omit them altogether.
                        outputModalities = if (stored.source == ModelSource.MANUAL) stored.outputModalities
                            else remote.outputModalities,
                        attachment = stored.attachment ?: remote.attachment,
                        toolCall = stored.toolCall ?: remote.toolCall,
                        tryUnknownCapabilities = stored.tryUnknownCapabilities,
                        contextWindow = remote.upstreamContextWindow ?: stored.contextWindow,
                        contextWindowOverride = configuredWindow,
                        reasoningOverride = stored.reasoningOverride,
                        reasoningCapabilitiesOverride = stored.reasoningCapabilitiesOverride,
                        source = if (stored.source == ModelSource.MANUAL) ModelSource.MANUAL else ModelSource.REMOTE,
                        createdAt = stored.createdAt,
                    ))
                }
                stored.source == ModelSource.MANUAL || (!accountCatalog && stored.source != ModelSource.REMOTE) -> add(stored)
            }
        }
        remoteByKey.forEach { (key, remote) ->
            if (key !in consumed && key in adopted) {
                require(remote.id.isNotBlank()) { "远端模型缺少本地标识" }
                add(remote.withNewChatDefaults().copy(
                    modelId = remote.modelId.trim(),
                    displayName = remote.displayName.trim().ifBlank { remote.modelId.trim() },
                    isBuiltIn = false,
                    contextWindowOverride = null,
                    source = ModelSource.REMOTE,
                ))
            }
        }
    }.mapIndexed { index, model -> model.copy(sortOrder = index) }
    val existingIds = existing.mapTo(mutableSetOf()) { it.id }
    val mergedIds = merged.mapTo(mutableSetOf()) { it.id }
    return RemoteModelReconciliation(merged, RemoteModelSyncResult(
        applied = true,
        fetchedCount = remoteByKey.size,
        addedCount = merged.count { it.id !in existingIds },
        removedCount = existing.count { it.id !in mergedIds },
    ))
}

fun String.normalizedModelId(): String = trim().lowercase()

fun Model.withNewChatDefaults(): Model = if (!catalogAcceptsChat()) this else copy(tryUnknownCapabilities = true)
