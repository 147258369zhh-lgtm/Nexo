package io.github.mangi.nexo.application.memory

import io.github.mangi.nexo.agent.memory.BreenoSyncEngine
import io.github.mangi.nexo.agent.memory.MemoryAutomationDao
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import io.github.mangi.nexo.agent.memory.MemoryReviewStore
import io.github.mangi.nexo.agent.memory.BreenoSyncOutcome
import io.github.mangi.nexo.agent.memory.BreenoSyncState
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.SqliteEmbeddingSemanticScorer
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.kernel.api.MemoryConflictResolution
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext

data class MemoryConflictItem(
    val candidate: MemoryEntry,
    val conflictingActive: List<MemoryEntry>,
)

data class MemoryVectorIndexStatus(
    val active: Boolean,
    val modelId: String?,
    val modelDisplayName: String?,
    val indexedCount: Int,
    val totalActiveCount: Int,
    val missingCount: Int,
)

/** Conflict review, pinning, sync and index coverage for one memory workspace. */
abstract class MemoryWorkspace {
    protected abstract val repository: MemoryReviewStore
    protected abstract val breenoSyncService: BreenoSyncEngine
    protected abstract fun memoryDao(): MemoryAutomationDao
    protected abstract fun embeddingProvider(): MemoryEmbeddingProvider
    protected abstract fun installedModelName(): String?
    protected abstract fun isLocalProvider(provider: MemoryEmbeddingProvider): Boolean
    protected abstract fun localModelName(id: String): String?
    protected abstract suspend fun <T> exclusive(block: suspend () -> T): T

    fun observeConflicts(): Flow<List<MemoryConflictItem>> =
        combine(
            repository.observeConflicts(),
            repository.observeActiveEntries(),
        ) { conflicts, activeEntries ->
            conflicts.map { candidate ->
                val matched = repository.conflictEntries(candidate, activeEntries)
                MemoryConflictItem(
                    candidate = candidate,
                    conflictingActive = matched,
                )
            }
        }

    suspend fun resolveConflict(
        candidateId: String,
        resolution: MemoryConflictResolution,
        mergedContent: String? = null,
        mergedTopic: String? = null,
    ): String? = withContext(Dispatchers.IO) {
        exclusive {
            repository.resolveConflict(
                candidateId = candidateId,
                resolution = resolution,
                mergedContent = mergedContent,
                mergedTopic = mergedTopic,
            )
        }
    }

    fun isPinned(entry: MemoryEntry): Boolean = entry.resolvedTier() == MemoryTier.L0_CORE

    suspend fun setPinned(entryId: String, pinned: Boolean): String? = withContext(Dispatchers.IO) {
        val updated = exclusive {
            repository.pin(entryId, pinned)
        }
        if (updated == null) "当前记忆无法修改置顶状态" else null
    }

    suspend fun readBreenoSyncState(): BreenoSyncState = withContext(Dispatchers.IO) {
        breenoSyncService.readState()
    }

    suspend fun updateBreenoSyncPolicy(policy: BreenoSyncPolicy): BreenoSyncState = withContext(Dispatchers.IO) {
        breenoSyncService.savePolicy(policy)
        breenoSyncService.readState()
    }

    suspend fun triggerBreenoManualSync(): Pair<BreenoSyncOutcome, BreenoSyncState> = withContext(Dispatchers.IO) {
        val outcome = breenoSyncService.syncNow()
        outcome to breenoSyncService.readState()
    }

    fun observeQueueSize(): Flow<Int> = repository.observeQueueSize()

    suspend fun readVectorIndexStatus(): MemoryVectorIndexStatus = withContext(Dispatchers.IO) {
        val provider = embeddingProvider()
        val ready = runCatching { provider.isReady() }.getOrDefault(false)
        val modelId = if (ready) {
            runCatching { provider.modelId }.getOrNull()?.takeIf(String::isNotBlank)
        } else {
            null
        }
        val installedName = runCatching {
            installedModelName()
        }.getOrNull()
        val displayName = when {
            !ready -> installedName
            isLocalProvider(provider) -> installedName ?: parseLocalModelLabel(modelId)
            else -> resolveModelDisplayName(modelId)
        }
        val now = System.currentTimeMillis()
        val dao = memoryDao()
        val activeEntries = dao.entries().filter {
            it.status == "active" && it.expiresAt?.let { expiry -> expiry > now } != false
        }
        val indexedCount = if (ready && modelId != null && activeEntries.isNotEmpty()) {
            activeEntries.map { it.id }.chunked(400).flatMap { chunk ->
                dao.embeddingsForEntries(chunk)
            }.filter { it.modelId == modelId }.mapTo(hashSetOf()) { it.entryId }.size
        } else {
            0
        }
        val total = activeEntries.size
        MemoryVectorIndexStatus(
            active = ready && modelId != null,
            modelId = modelId,
            modelDisplayName = displayName,
            indexedCount = indexedCount,
            totalActiveCount = total,
            missingCount = (total - indexedCount).coerceAtLeast(0),
        )
    }

    suspend fun backfillVectorEmbeddings(maxEntries: Int = 512): Pair<Int, MemoryVectorIndexStatus> =
        withContext(Dispatchers.IO) {
            val provider = embeddingProvider()
            var remaining = maxEntries.coerceIn(1, 2000)
            var totalIndexed = 0
            val dao = memoryDao()
            while (remaining > 0) {
                val batchLimit = remaining.coerceAtMost(64)
                val batchIndexed = exclusive {
                    SqliteEmbeddingSemanticScorer.backfillMissingEmbeddingsIfAvailable(
                        dao = dao,
                        provider = provider,
                        limit = batchLimit,
                    )
                }
                if (batchIndexed <= 0) break
                totalIndexed += batchIndexed
                remaining -= batchIndexed
            }
            totalIndexed to readVectorIndexStatus()
        }

    private fun resolveModelDisplayName(modelId: String?): String? {
        if (modelId.isNullOrBlank()) return null
        val localLabel = parseLocalModelLabel(modelId)
        if (localLabel != null) return localLabel
        return modelId
    }

    private fun parseLocalModelLabel(modelId: String?): String? {
        if (modelId.isNullOrBlank() || !modelId.startsWith("local:")) return null
        val recordId = modelId.removePrefix("local:").substringBefore(':').takeIf(String::isNotBlank) ?: return null
        return runCatching { localModelName(recordId) }.getOrNull() ?: recordId
    }
}
