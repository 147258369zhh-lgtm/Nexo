package io.github.mangi.nexo.storage

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.fork.jobs.JobEventEntity
import io.github.mangi.nexo.fork.jobs.JobKernelDao
import io.github.mangi.nexo.fork.jobs.JobLeaseEntity
import io.github.mangi.nexo.fork.jobs.JobRecordEntity
import io.github.mangi.nexo.fork.meeting.MeetingDao
import io.github.mangi.nexo.fork.meeting.MeetingEventEntity
import io.github.mangi.nexo.fork.meeting.MeetingMessageEntity
import io.github.mangi.nexo.fork.meeting.MeetingParticipantContextEntity
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.fork.meeting.MeetingTaskEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskAttentionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskDao
import io.github.mangi.nexo.fork.tasks.AgentTaskDefinitionEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskEventEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskLeaseEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskRunEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskScheduleEntity
import io.github.mangi.nexo.fork.tasks.AutomationTriggerDao
import io.github.mangi.nexo.fork.tasks.AutomationTriggerEntity
import io.github.mangi.nexo.fork.tasks.ProactiveProposalDao
import io.github.mangi.nexo.fork.tasks.ProactiveProposalEntity

@Entity(
    tableName = "notification_history",
    indices = [
        Index(value = ["posted_at"]),
        Index(value = ["package_name", "posted_at"]),
    ],
)
internal data class NotificationHistoryEntity(
    @PrimaryKey @ColumnInfo(name = "notification_key") val notificationKey: String,
    @ColumnInfo(name = "package_name") val packageName: String,
    val title: String?,
    val text: String?,
    @ColumnInfo(name = "sub_text") val subText: String?,
    @ColumnInfo(name = "posted_at") val postedAt: Long,
)

@Dao
internal interface NotificationHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(row: NotificationHistoryEntity)

    @Query("DELETE FROM notification_history WHERE posted_at < :cutoff")
    fun deleteOlderThan(cutoff: Long)

    @Query(
        "DELETE FROM notification_history WHERE notification_key NOT IN (" +
            "SELECT notification_key FROM notification_history ORDER BY posted_at DESC LIMIT :maxRecords" +
            ")",
    )
    fun pruneToLimit(maxRecords: Int)

    @Transaction
    fun recordAndPrune(row: NotificationHistoryEntity, cutoff: Long, maxRecords: Int) {
        upsert(row)
        deleteOlderThan(cutoff)
        pruneToLimit(maxRecords)
    }

    @Query(
        "SELECT * FROM notification_history " +
            "WHERE posted_at >= :minPostedAt " +
            "AND (:packageName = '' OR package_name = :packageName) " +
            "AND (:likePattern = '' OR title LIKE :likePattern ESCAPE '\\' " +
            "OR text LIKE :likePattern ESCAPE '\\' " +
            "OR sub_text LIKE :likePattern ESCAPE '\\') " +
            "ORDER BY posted_at DESC LIMIT :limit",
    )
    fun search(
        minPostedAt: Long,
        packageName: String,
        likePattern: String,
        limit: Int,
    ): List<NotificationHistoryEntity>

    @Query("DELETE FROM notification_history")
    fun clear()
}

@Database(
    entities = [
        AgentTaskDefinitionEntity::class,
        AgentTaskScheduleEntity::class,
        AgentTaskRunEntity::class,
        AgentTaskLeaseEntity::class,
        AgentTaskEventEntity::class,
        AgentTaskAttentionEntity::class,
        AutomationTriggerEntity::class,
        MeetingRoomEntity::class,
        MeetingParticipantEntity::class,
        MeetingMessageEntity::class,
        MeetingTaskEntity::class,
        MeetingEventEntity::class,
        MeetingParticipantContextEntity::class,
        NotificationHistoryEntity::class,
        JobRecordEntity::class,
        JobLeaseEntity::class,
        JobEventEntity::class,
        ProactiveProposalEntity::class,
    ],
    version = DatabaseRegistry.AUTOMATION_DB_VERSION,
    exportSchema = true,
)
internal abstract class NexoAutomationDatabase : RoomDatabase() {
    abstract fun agentTaskDao(): AgentTaskDao
    abstract fun triggerDao(): AutomationTriggerDao
    abstract fun meetingDao(): MeetingDao
    abstract fun notificationHistoryDao(): NotificationHistoryDao
    abstract fun jobKernelDao(): JobKernelDao
    abstract fun proactiveProposalDao(): ProactiveProposalDao

    companion object {
        const val DATABASE_NAME: String = DatabaseRegistry.AUTOMATION_DB_NAME

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_records` (" +
                        "`id` TEXT NOT NULL, " +
                        "`domain` TEXT NOT NULL, " +
                        "`subject_id` TEXT NOT NULL, " +
                        "`parent_job_id` TEXT, " +
                        "`idempotency_key` TEXT, " +
                        "`state` TEXT NOT NULL, " +
                        "`owner_id` TEXT, " +
                        "`attempt` INTEGER NOT NULL, " +
                        "`wakeup_tier` TEXT, " +
                        "`error_code` TEXT, " +
                        "`error_message` TEXT, " +
                        "`metadata_json` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`started_at` INTEGER, " +
                        "`finished_at` INTEGER, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_records_parent_job_id` ON `job_records` (`parent_job_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_records_domain_subject_id_state` ON `job_records` (`domain`, `subject_id`, `state`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_job_records_idempotency_key` ON `job_records` (`idempotency_key`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_leases` (" +
                        "`job_id` TEXT NOT NULL, " +
                        "`owner_id` TEXT NOT NULL, " +
                        "`acquired_at` INTEGER NOT NULL, " +
                        "`heartbeat_at` INTEGER NOT NULL, " +
                        "`expires_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`job_id`), " +
                        "FOREIGN KEY(`job_id`) REFERENCES `job_records`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_leases_expires_at` ON `job_leases` (`expires_at`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_events` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`job_id` TEXT NOT NULL, " +
                        "`event_type` TEXT NOT NULL, " +
                        "`payload_json` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "FOREIGN KEY(`job_id`) REFERENCES `job_records`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_events_job_id_created_at` ON `job_events` (`job_id`, `created_at`)")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `proactive_proposals` (" +
                        "`id` TEXT NOT NULL, " +
                        "`dedup_key` TEXT NOT NULL, " +
                        "`category` TEXT NOT NULL, " +
                        "`urgency` TEXT NOT NULL, " +
                        "`delivery_mode` TEXT NOT NULL, " +
                        "`status` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`short_summary` TEXT NOT NULL, " +
                        "`source_package` TEXT, " +
                        "`action_type` TEXT NOT NULL, " +
                        "`action_payload_json` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`snooze_until` INTEGER, " +
                        "`expires_at` INTEGER, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_proactive_proposals_dedup_key` ON `proactive_proposals` (`dedup_key`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_proactive_proposals_status_created_at` ON `proactive_proposals` (`status`, `created_at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_proactive_proposals_category_status` ON `proactive_proposals` (`category`, `status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_proactive_proposals_expires_at` ON `proactive_proposals` (`expires_at`)")
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `agent_task_definitions` ADD COLUMN `memo` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `agent_task_runs` ADD COLUMN `delivery_state` TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE `agent_task_runs` ADD COLUMN `notified` INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var instance: NexoAutomationDatabase? = null
        @Volatile
        private var ownerContext: Context? = null

        fun get(context: Context): NexoAutomationDatabase {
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
                    NexoAutomationDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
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
