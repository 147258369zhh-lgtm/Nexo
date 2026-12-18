package io.github.mangi.nexo.storage

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.data.db.AgentTextChunkEntity
import io.github.mangi.nexo.data.db.RuntimeArchiveEventEntity
import io.github.mangi.nexo.data.db.RuntimeArchiveRunEntity
import io.github.mangi.nexo.data.db.RuntimeInFlightEventEntity
import io.github.mangi.nexo.data.db.RuntimeInFlightRunEntity
import io.github.mangi.nexo.data.db.RuntimeResultEntity
import io.github.mangi.nexo.data.db.RuntimeRunDao

@Database(
    entities = [
        AgentTextChunkEntity::class,
        RuntimeResultEntity::class,
        RuntimeArchiveRunEntity::class,
        RuntimeArchiveEventEntity::class,
        RuntimeInFlightRunEntity::class,
        RuntimeInFlightEventEntity::class,
        ApprovalAuditEntity::class,
        ApprovalAuditMigrationEntity::class,
        PendingApprovalEntity::class,
    ],
    version = DatabaseRegistry.RUN_DB_VERSION,
    exportSchema = true,
)
internal abstract class NexoRunDatabase : RoomDatabase() {
    abstract fun runtimeRunDao(): RuntimeRunDao
    abstract fun approvalAuditDao(): ApprovalAuditDao
    abstract fun pendingApprovalDao(): PendingApprovalDao

    companion object {
        const val DATABASE_NAME: String = DatabaseRegistry.RUN_DB_NAME

        @Volatile
        private var instance: NexoRunDatabase? = null
        @Volatile
        private var ownerContext: Context? = null

        fun get(context: Context): NexoRunDatabase {
            DatabaseRegistry.requireAccess(context, DATABASE_NAME)
            val app = context.applicationContext ?: context
            val existing = instance
            if (existing != null && ownerContext === app) return existing
            return synchronized(this) {
                val current = instance
                if (current != null) {
                    if (ownerContext === app) return@synchronized current
                    runCatching { current.close() }
                    instance = null
                    ownerContext = null
                }
                Room.databaseBuilder(
                    app,
                    NexoRunDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addCallback(object : Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            NexoRunLedgerSchema.install(db)
                        }

                        override fun onOpen(db: SupportSQLiteDatabase) {
                            NexoRunLedgerSchema.install(db)
                        }
                    })
                    .build()
                    .also {
                        instance = it
                        ownerContext = app
                    }
            }
        }

        internal fun isOpen(): Boolean = instance != null

        @VisibleForTesting
        internal fun closeForTests() {
            synchronized(this) {
                instance?.close()
                instance = null
                ownerContext = null
            }
        }
    }
}
