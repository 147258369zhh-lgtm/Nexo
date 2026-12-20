package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import kotlinx.coroutines.CancellationException

/**
 * Pure SQLite Int8 vector index + semantic scorer plugging into [io.github.zhh_lgtm.nexo.memory.MemoryHybridRetriever].
 * Returns an empty/null signal transparently when no provider or matching embeddings exist so callers never invent scores.
 */
class SqliteEmbeddingSemanticScorer(
    private val dao: MemoryAutomationDao,
    private val provider: MemoryEmbeddingProvider,
) : MemorySemanticScorer<MemoryEntry> {
    override suspend fun scores(query: String, entries: List<MemoryEntry>): Map<String, Double> {
        if (entries.isEmpty()) return emptyMap()
        val vector = MemoryEmbeddingIndex.query(provider, query)
            ?: return emptyMap()
        val scores = linkedMapOf<String, Double>()
        for (chunk in entries.map { it.id }.distinct().chunked(400)) {
            for (row in dao.embeddingsForEntries(chunk)) {
                vector.score(row.modelId, row.dimension, row.vectorBlob)?.let { scores[row.entryId] = it }
            }
        }
        return scores
    }

    companion object {
        suspend fun indexEntryIfAvailable(
            dao: MemoryAutomationDao,
            entry: MemoryEntry,
            provider: MemoryEmbeddingProvider?,
        ): Boolean {
            return try {
                MemoryEmbeddingIndex.index(entry, provider) { modelId, dimension, blob ->
                    dao.saveEmbeddingIfCurrent(
                        entry, MemoryEmbeddingRow(entry.id, modelId, dimension, blob, System.currentTimeMillis()),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }

        suspend fun backfillMissingEmbeddingsIfAvailable(
            dao: MemoryAutomationDao,
            provider: MemoryEmbeddingProvider?,
            limit: Int = 64,
        ): Int {
            val active = provider?.takeIf { runCatching { it.isReady() }.getOrDefault(false) } ?: return 0
            val modelId = active.modelId.takeIf(String::isNotBlank) ?: return 0
            val missingIds = dao.entryIdsWithoutEmbeddings(modelId, limit.coerceIn(1, 200))
            var indexed = 0
            for (id in missingIds) {
                val entry = dao.entry(id) ?: continue
                if (indexEntryIfAvailable(dao, entry, active)) indexed++
            }
            return indexed
        }
    }
}
