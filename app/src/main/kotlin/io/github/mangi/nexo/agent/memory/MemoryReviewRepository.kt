package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase

internal class MemoryReviewRepository private constructor(
    db: LearningDatabase,
    clock: () -> Long,
    private val afterWrite: (MemoryAutomationDao, MemoryEntry, String) -> Unit,
) : MemoryReviewStore(db, db.memoryDao(), db.memorySearchIndex, clock) {
    constructor(db: LearningDatabase, clock: () -> Long = System::currentTimeMillis) :
        this(db, clock, { dao, entry, reason -> publish(dao, entry, reason) })

    override fun emitMemoryUpdated(entry: MemoryEntry, reason: String) = afterWrite(dao, entry, reason)

    override suspend fun withBackupLock(block: suspend () -> Unit) = NexoBackupOperations.exclusive(block = block)
    override suspend fun memoryEnabled() = AgentMemoryRepository.isEnabled()

    override suspend fun backfillEmbeddings() {
        SqliteEmbeddingSemanticScorer.backfillMissingEmbeddingsIfAvailable(dao, MemoryEmbeddingRegistry.provider)
    }

    companion object {
        @Volatile
        private var hostContext: android.content.Context? = null

        @Volatile
        internal var onMemoryUpdatedForTests: ((MemoryEntry, String) -> Unit)? = null

        fun bindContext(context: android.content.Context) {
            hostContext = context.applicationContext ?: context
        }

        fun open(context: android.content.Context): MemoryReviewRepository {
            bindContext(context)
            return MemoryReviewRepository(LearningDatabase.get(context))
        }

        /** Delay embeddings and automation until the entire receipt or import has committed. */
        suspend fun <T> transaction(db: LearningDatabase, block: suspend (MemoryReviewRepository) -> T): T {
            val pending = mutableListOf<Pair<MemoryEntry, String>>()
            val repository = MemoryReviewRepository(db, System::currentTimeMillis) { _, entry, reason ->
                pending += entry to reason
            }
            val result = db.withTransaction { block(repository) }
            for ((entry, reason) in pending) publish(db.memoryDao(), entry, reason)
            return result
        }

        private fun publish(dao: MemoryAutomationDao, entry: MemoryEntry, reason: String) {
            MemoryEmbeddingIndexer.scheduleIndex(dao, entry)
            onMemoryUpdatedForTests?.let { hook ->
                hook(entry, reason)
                return
            }
            val ctx = hostContext ?: return
            try {
                val payload = org.json.JSONObject()
                    .put("entryId", entry.id)
                    .put("scope", entry.scope)
                    .put("layer", entry.layer)
                    .put("topic", entry.topic)
                    .put("reason", reason)
                io.github.mangi.nexo.fork.tasks.AutomationTriggers.signal(
                    ctx,
                    io.github.mangi.nexo.fork.tasks.AutomationTrigger.MEMORY_UPDATED,
                    "memory:${entry.id}:${entry.updatedAt}:$reason",
                    payload,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warnThrottled("memory_updated_signal_failed") {
                    "Memory event unavailable: type=${failure.safeLogType()}"
                }
            }
        }
    }
}
