package io.github.mangi.nexo.application.memory

import android.content.Context
import io.github.mangi.nexo.agent.memory.BreenoSyncOutcome
import io.github.mangi.nexo.agent.memory.BreenoSyncState
import io.github.mangi.nexo.agent.memory.ColorOsBreenoMemorySyncScheduler
import io.github.mangi.nexo.agent.memory.ColorOsBreenoMemorySyncService
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.PersonaMarkdownSnapshot
import io.github.mangi.nexo.agent.memory.SqliteEmbeddingSemanticScorer
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.kernel.api.BreenoSyncPolicy
import io.github.zhh_lgtm.nexo.kernel.api.MemoryConflictResolution
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext

internal data class MemoryConflictItem(
    val candidate: MemoryEntry,
    val conflictingActive: List<MemoryEntry>,
)

internal data class MemoryVectorIndexStatus(
    val active: Boolean,
    val modelId: String?,
    val modelDisplayName: String?,
    val indexedCount: Int,
    val totalActiveCount: Int,
    val missingCount: Int,
)

/**
 * Application-layer facade for the 3-Layer Memory workspace UI.
 * Keeps UI screens free of direct database, DAO, and DataStore references.
 */
internal class MemoryWorkspaceFacade(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val database: LearningDatabase by lazy { LearningDatabase.get(appContext) }
    private val repository: MemoryReviewRepository by lazy { MemoryReviewRepository(database) }
    private val breenoSyncService: ColorOsBreenoMemorySyncService by lazy {
        ColorOsBreenoMemorySyncService(appContext, database)
    }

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
        NexoBackupOperations.exclusive {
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
        val updated = NexoBackupOperations.exclusive {
            repository.pin(entryId, pinned)
        }
        if (updated == null) "当前记忆无法修改置顶状态" else null
    }

    suspend fun readPersonaMarkdown(): PersonaMarkdownSnapshot = withContext(Dispatchers.IO) {
        NexoMemoryWorkspace.personaMarkdownSnapshot(appContext)
    }

    suspend fun savePersonaMarkdown(markdown: String): Result<PersonaMarkdownSnapshot> = withContext(Dispatchers.IO) {
        NexoMemoryWorkspace.savePersonaMarkdown(appContext, markdown)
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
        val provider = MemoryEmbeddingRegistry.provider ?: MemoryEmbeddingRegistry.installDefault(appContext)
        val ready = runCatching { provider.isReady() }.getOrDefault(false)
        val modelId = if (ready) {
            runCatching { provider.modelId }.getOrNull()?.takeIf(String::isNotBlank)
        } else {
            null
        }
        val installedRecord = runCatching {
            LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(appContext)
        }.getOrNull()
        val displayName = when {
            !ready -> installedRecord?.displayName
            provider is LocalEmbeddingMemoryProvider -> installedRecord?.displayName ?: parseLocalModelLabel(modelId)
            else -> resolveModelDisplayName(modelId)
        }
        val now = System.currentTimeMillis()
        val dao = database.memoryDao()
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
            val provider = MemoryEmbeddingRegistry.provider ?: MemoryEmbeddingRegistry.installDefault(appContext)
            var remaining = maxEntries.coerceIn(1, 2000)
            var totalIndexed = 0
            val dao = database.memoryDao()
            while (remaining > 0) {
                val batchLimit = remaining.coerceAtMost(64)
                val batchIndexed = NexoBackupOperations.exclusive {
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
        return runCatching { LocalEmbeddingRuntime.resolveRecord(recordId)?.displayName }.getOrNull() ?: recordId
    }

    fun enqueueBreenoManualSync() {
        ColorOsBreenoMemorySyncScheduler.enqueueManualSync(appContext)
    }
}
