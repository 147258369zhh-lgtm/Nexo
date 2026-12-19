package io.github.mangi.nexo.storage

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.agent.runtime.AgentMetricChildEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricDailyRollupEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricMetaEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricModelEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricRequestEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricTraceEntity
import io.github.mangi.nexo.agent.runtime.AgentMetricsDao
import io.github.mangi.nexo.agent.runtime.AgentMetricsWriters
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsRecord
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceEntity
import io.github.mangi.nexo.agent.runtime.LocalModelMetricEntity
import io.github.mangi.nexo.agent.runtime.LocalModelMetricsDao
import io.github.mangi.nexo.agent.runtime.RuntimePhaseSample

@Database(
    entities = [
        AgentRunMetricsRecord::class,
        AgentMetricTraceEntity::class,
        AgentMetricModelEntity::class,
        AgentMetricMetaEntity::class,
        AgentTokenPriceEntity::class,
        AgentMetricChildEntity::class,
        AgentMetricRequestEntity::class,
        RuntimePhaseSample::class,
        LocalModelMetricEntity::class,
        AgentMetricDailyRollupEntity::class,
    ],
    version = DatabaseRegistry.METRICS_DB_VERSION,
    exportSchema = true,
)
abstract class NexoMetricsDatabase : RoomDatabase() {
    abstract fun runMetricsDao(): AgentMetricsDao
    abstract fun localModelMetricsDao(): LocalModelMetricsDao

    fun dao(): AgentMetricsDao = runMetricsDao()

    companion object {
        const val NAME: String = DatabaseRegistry.METRICS_DB_NAME
        const val DATABASE_NAME: String = DatabaseRegistry.METRICS_DB_NAME

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `metric_runs` ADD COLUMN `rolledUp` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `metric_daily_rollups` (" +
                        "`dayEpoch` INTEGER NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "`providerId` TEXT NOT NULL, " +
                        "`modelId` TEXT NOT NULL, " +
                        "`modelName` TEXT NOT NULL, " +
                        "`currency` TEXT NOT NULL, " +
                        "`runCount` INTEGER NOT NULL, " +
                        "`succeededCount` INTEGER NOT NULL, " +
                        "`failedCount` INTEGER NOT NULL, " +
                        "`inputTokens` INTEGER NOT NULL, " +
                        "`outputTokens` INTEGER NOT NULL, " +
                        "`reasoningTokens` INTEGER NOT NULL, " +
                        "`cachedTokens` INTEGER NOT NULL, " +
                        "`estimatedCostMicros` INTEGER NOT NULL, " +
                        "`durationMs` INTEGER NOT NULL, " +
                        "`toolCalls` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`dayEpoch`, `source`, `providerId`, `modelId`, `currency`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_metric_daily_rollups_dayEpoch` ON `metric_daily_rollups` (`dayEpoch`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_metric_daily_rollups_providerId_modelId` ON `metric_daily_rollups` (`providerId`, `modelId`)")
            }
        }

        @Volatile
        private var instance: NexoMetricsDatabase? = null
        @Volatile
        private var ownerContext: Context? = null

        fun get(context: Context): NexoMetricsDatabase {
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
                    NexoMetricsDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addMigrations(MIGRATION_1_2)
                    .enableMultiInstanceInvalidation()
                    .build()
                    .also {
                        instance = it
                        ownerContext = app
                    }
            }
        }

        internal fun isOpen(): Boolean = instance != null

        @VisibleForTesting
        fun closeForTests(terminatedApplication: Context? = null) =
            AgentMetricsWriters.drainAndClose(terminatedApplication) {
                synchronized(this) {
                    instance?.close()
                    instance = null
                    ownerContext = null
                }
            }
    }
}
