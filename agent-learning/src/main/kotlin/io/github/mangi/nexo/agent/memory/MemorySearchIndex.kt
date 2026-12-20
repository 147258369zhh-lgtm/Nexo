package io.github.mangi.nexo.agent.memory

import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owned by the database so concurrent repositories share one lexical backfill. */
class MemorySearchIndex(
    private val db: RoomDatabase,
    private val dao: MemoryAutomationDao,
) {
    private val gate = Mutex()

    @Volatile
    private var ready = false

    internal suspend fun ensureReady() {
        if (ready) return
        gate.withLock {
            if (ready) return@withLock
            while (true) {
                val count = db.withTransaction {
                    val batch = dao.unindexedEntries()
                    if (batch.isNotEmpty()) dao.insertTokens(batch.flatMap(MemoryLexicalIndex::forEntry))
                    batch.size
                }
                if (count == 0) break
            }
            ready = true
        }
    }
}
