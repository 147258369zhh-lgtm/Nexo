package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntimePhase
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import io.github.zhh_lgtm.nexo.memory.MemoryVectorCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

internal object MemoryEmbeddingRegistry {
    @Volatile
    var provider: MemoryEmbeddingProvider? = null

    /**
     * Installs the production [LocalEmbeddingMemoryProvider] bridge without blocking startup or
     * requiring an embedding model to be configured. Preserves an existing explicit provider
     * (such as a test double) unless [overwrite] is true.
     */
    fun installDefault(context: Context, overwrite: Boolean = false): MemoryEmbeddingProvider {
        val existing = provider
        if (!overwrite && existing != null) return existing
        val bridge = LocalEmbeddingMemoryProvider(context.applicationContext)
        provider = bridge
        return bridge
    }
}

/**
 * Production bridge from 3-Layer Memory semantic recall/indexing to [LocalEmbeddingRuntime].
 * Strictly non-throwing and non-blocking when no local embedding model is installed or ready.
 */
internal class LocalEmbeddingMemoryProvider(
    private val appContext: Context,
    private val resolveReadyRecord: () -> LocalModelRecord? = { resolveInstalledEmbeddingRecord(appContext) },
    private val embedder: suspend (Context, LocalModelRecord, String) -> FloatArray? = { ctx, record, text ->
        LocalEmbeddingRuntime.embed(ctx, record, text).vector
    },
) : MemoryEmbeddingProvider {
    override val modelId: String
        get() = runCatching { resolveReadyRecord() }.getOrNull()?.let { record ->
            val hash = record.sha256.take(12).ifBlank { "local" }
            "local:${record.id}:$hash"
        } ?: UNCONFIGURED_MODEL_ID

    override fun isReady(): Boolean = runCatching { resolveReadyRecord() != null }.getOrDefault(false)

    override suspend fun embed(text: String): FloatArray? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val record = runCatching { resolveReadyRecord() }.getOrNull() ?: return null
        return try {
            embedder(appContext, record, trimmed)?.takeIf { vec ->
                vec.isNotEmpty() && vec.all(Float::isFinite)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val UNCONFIGURED_MODEL_ID = "local:unconfigured"

        internal fun resolveInstalledEmbeddingRecord(context: Context): LocalModelRecord? {
            val activeId = runCatching { LocalEmbeddingRuntime.activeRecordId() }.getOrNull()
            if (activeId != null) {
                val active = runCatching { LocalEmbeddingRuntime.resolveRecord(activeId) }.getOrNull()
                if (active != null && isUsableEmbeddingRecord(context, active)) {
                    return active
                }
            }
            val phase = runCatching { LocalEmbeddingRuntime.state.value.phase }.getOrNull()
            if (phase == LocalEmbeddingRuntimePhase.FAILED || phase == LocalEmbeddingRuntimePhase.STOPPING) {
                return null
            }
            val installed = runCatching {
                LocalModelRepository.recordsForAbility(input = "text", output = "embedding")
            }.getOrDefault(emptyList())
            return installed.firstOrNull { isUsableEmbeddingRecord(context, it) }
        }

        private fun isUsableEmbeddingRecord(context: Context, record: LocalModelRecord): Boolean {
            if (record.format != LocalModelFormat.LITERT_LM) return false
            if ("embedding" !in record.outputModalities || "text" !in record.inputModalities) return false
            return runCatching { LocalModelRepository.artifactFile(context, record).isFile }.getOrDefault(false)
        }
    }
}

/**
 * Best-effort async vector indexing dispatcher invoked after memory writes commit.
 * Spawns zero coroutines when no embedding provider is installed and ready.
 */
internal object MemoryEmbeddingIndexer {
    private val defaultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    internal var scopeOverrideForTesting: CoroutineScope? = null

    fun scheduleIndex(
        dao: MemoryAutomationDao,
        entry: MemoryEntry,
        provider: MemoryEmbeddingProvider? = MemoryEmbeddingRegistry.provider,
    ): Job? {
        if (entry.status != "active" || entry.content.isBlank()) return null
        val active = provider?.takeIf { runCatching { it.isReady() }.getOrDefault(false) } ?: return null
        val targetScope = scopeOverrideForTesting ?: defaultScope
        return targetScope.launch {
            try {
                val latest = dao.entry(entry.id) ?: return@launch
                if (latest.status != "active") return@launch
                SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(dao, latest, active)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Best-effort indexing never fails memory writes or test teardown.
            }
        }
    }
}

/**
 * Pure SQLite Int8 vector index + semantic scorer plugging into [io.github.zhh_lgtm.nexo.memory.MemoryHybridRetriever].
 * Returns an empty/null signal transparently when no provider or matching embeddings exist so callers never invent scores.
 */
internal class SqliteEmbeddingSemanticScorer(
    private val dao: MemoryAutomationDao,
    private val provider: MemoryEmbeddingProvider,
) : MemorySemanticScorer<MemoryEntry> {
    override suspend fun scores(query: String, entries: List<MemoryEntry>): Map<String, Double> {
        if (entries.isEmpty() || query.isBlank()) return emptyMap()
        if (!runCatching { provider.isReady() }.getOrDefault(false)) return emptyMap()
        val queryVec = provider.embed(query.take(1_000)) ?: return emptyMap()
        if (queryVec.isEmpty()) return emptyMap()
        val activeModelId = provider.modelId

        val rowsByEntry = entries.map { it.id }.chunked(400).flatMap { chunk ->
            dao.embeddingsForEntries(chunk)
        }.associateBy { it.entryId }
        if (rowsByEntry.isEmpty()) return emptyMap()

        val out = linkedMapOf<String, Double>()
        for (entry in entries) {
            val row = rowsByEntry[entry.id] ?: continue
            if (row.modelId != activeModelId) continue
            val cosine = MemoryVectorCodec.cosineSimilarity(queryVec, row.vectorBlob)
            val normalized = ((cosine + 1.0) * 0.5).coerceIn(0.0, 1.0)
            out[entry.id] = normalized
        }
        return out
    }

    companion object {
        fun ifAvailable(context: Context): SqliteEmbeddingSemanticScorer? {
            val activeProvider = MemoryEmbeddingRegistry.provider
                ?.takeIf { runCatching { it.isReady() }.getOrDefault(false) }
                ?: return null
            return SqliteEmbeddingSemanticScorer(LearningDatabase.get(context).memoryDao(), activeProvider)
        }

        suspend fun indexEntryIfAvailable(
            dao: MemoryAutomationDao,
            entry: MemoryEntry,
            provider: MemoryEmbeddingProvider? = MemoryEmbeddingRegistry.provider,
        ): Boolean {
            val active = provider?.takeIf { runCatching { it.isReady() }.getOrDefault(false) } ?: return false
            if (entry.status != "active" || entry.content.isBlank()) return false
            return try {
                val vec = active.embed("${entry.topic}\n${entry.content}".take(1_500)) ?: return false
                if (vec.isEmpty() || !vec.all(Float::isFinite)) return false
                val modelId = active.modelId
                if (modelId.isBlank()) return false
                val encoded = MemoryVectorCodec.encode(vec)
                dao.upsertEmbedding(
                    MemoryEmbeddingRow(
                        entryId = entry.id,
                        modelId = modelId,
                        dimension = vec.size,
                        vectorBlob = encoded,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }

        suspend fun backfillMissingEmbeddingsIfAvailable(
            dao: MemoryAutomationDao,
            provider: MemoryEmbeddingProvider? = MemoryEmbeddingRegistry.provider,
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
