package io.github.mangi.nexo.fork.learning

import android.content.Context
import io.github.mangi.nexo.storage.NexoCoreDatabase
import java.util.UUID

class LearningRepository(
    private val database: NexoCoreDatabase,
    clock: () -> Long = System::currentTimeMillis,
    ids: () -> String = { UUID.randomUUID().toString() },
    notice: (String) -> Unit = {},
) : LearningStore(database, database.learningDao(), clock, ids, notice) {
    companion object {
        @Volatile
        private var instance: LearningRepository? = null

        fun get(context: Context): LearningRepository {
            val appContext = context.applicationContext
            val database = NexoCoreDatabase.get(appContext)
            return instance?.takeIf { it.database === database } ?: synchronized(this) {
                instance?.takeIf { it.database === database } ?: LearningRepository(
                    database,
                    notice = { io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore.status(appContext, it) },
                ).also { instance = it }
            }
        }
    }
}
