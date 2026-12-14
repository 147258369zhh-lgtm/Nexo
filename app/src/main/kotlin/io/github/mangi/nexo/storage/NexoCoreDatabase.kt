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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.agent.memory.MemoryAutomationDao
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRow
import io.github.mangi.nexo.agent.memory.MemoryEntityEdge
import io.github.mangi.nexo.agent.memory.MemoryEntityNode
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryJob
import io.github.mangi.nexo.agent.memory.MemorySearchToken
import io.github.mangi.nexo.agent.memory.kb.KbChunkEntity
import io.github.mangi.nexo.agent.memory.kb.KbDocumentEntity
import io.github.mangi.nexo.agent.memory.kb.KbTableEntity
import io.github.mangi.nexo.agent.memory.kb.KbTableRowEntity
import io.github.mangi.nexo.agent.memory.kb.LegacyKnowledgeGraphRepair
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseDao
import io.github.mangi.nexo.agent.skill.SkillEvolutionDao
import io.github.mangi.nexo.agent.skill.SkillExperience
import io.github.mangi.nexo.agent.skill.SkillRecipe
import io.github.mangi.nexo.agent.skill.SkillRecipeVersion
import io.github.mangi.nexo.agent.workflow.NotebookDao
import io.github.mangi.nexo.agent.workflow.NotebookFolder
import io.github.mangi.nexo.agent.workflow.NotebookMetadata
import io.github.mangi.nexo.agent.workflow.NotebookNote
import io.github.mangi.nexo.agent.workflow.NotebookVersion
import io.github.mangi.nexo.data.db.AgentTextChunkEntity
import io.github.mangi.nexo.data.db.BranchSetupReceiptEntity
import io.github.mangi.nexo.data.db.CharacterDao
import io.github.mangi.nexo.data.db.CharacterEntity
import io.github.mangi.nexo.data.db.ConversationBranchEntity
import io.github.mangi.nexo.data.db.ConversationBranchSetupEntity
import io.github.mangi.nexo.data.db.ConversationContextCheckpointEntity
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.ConversationMessageOriginEntity
import io.github.mangi.nexo.data.db.ConversationStateEntity
import io.github.mangi.nexo.data.db.CredentialVaultDao
import io.github.mangi.nexo.data.db.CredentialVaultEntity
import io.github.mangi.nexo.data.db.McpServerDao
import io.github.mangi.nexo.data.db.McpServerEntity
import io.github.mangi.nexo.data.db.ProviderDao
import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.db.ProviderModelEntity
import io.github.mangi.nexo.data.db.SkillDao
import io.github.mangi.nexo.data.db.SkillRegistryEntity
import io.github.mangi.nexo.data.db.UserPersonaEntity
import io.github.mangi.nexo.fork.conversations.ConversationArchiveEventEntity
import io.github.mangi.nexo.fork.conversations.ConversationArchiveSettingsEntity
import io.github.mangi.nexo.fork.conversations.ConversationExtensionDao
import io.github.mangi.nexo.fork.conversations.ConversationExtensionEntity
import io.github.mangi.nexo.fork.conversations.ConversationFolderEntity
import io.github.mangi.nexo.fork.learning.LearningCandidateEntity
import io.github.mangi.nexo.fork.learning.LearningDao
import io.github.mangi.nexo.fork.learning.LearningEvidenceEntity
import io.github.mangi.nexo.fork.learning.LearningFeedbackEntity
import io.github.mangi.nexo.fork.learning.LearningRuleChangeEntity
import io.github.mangi.nexo.fork.learning.LearningRuleEntity
import io.github.mangi.nexo.fork.learning.LearningRuleVersionEntity
import io.github.mangi.nexo.fork.projects.ProjectDao
import io.github.mangi.nexo.fork.projects.ProjectEntity
import io.github.mangi.nexo.fork.projects.ProjectSubjectBindingEntity
import kotlinx.coroutines.sync.Mutex

@Entity(
    tableName = "memory_prompt_usage",
    indices = [
        Index(
            value = ["entry_id", "version", "operation_id", "model", "included"],
            unique = true,
        ),
        Index(value = ["submitted_at"]),
        Index(value = ["entry_id", "submitted_at"]),
    ],
)
internal data class MemoryPromptUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "entry_id") val entryId: String,
    val scope: String,
    val version: String,
    @ColumnInfo(name = "source_kind") val sourceKind: String,
    @ColumnInfo(name = "operation_id") val operationId: String,
    val model: String,
    @ColumnInfo(name = "submitted_at") val submittedAt: Long,
    val included: Boolean,
)

@Dao
internal interface MemoryPromptUsageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAll(rows: List<MemoryPromptUsageEntity>)

    @Query("SELECT * FROM memory_prompt_usage ORDER BY submitted_at DESC, id DESC LIMIT :limit")
    fun recentAll(limit: Int = 100): List<MemoryPromptUsageEntity>

    @Query("SELECT * FROM memory_prompt_usage WHERE entry_id = :entryId ORDER BY submitted_at DESC, id DESC LIMIT :limit")
    fun recentForEntry(entryId: String, limit: Int = 20): List<MemoryPromptUsageEntity>

    @Query(
        "SELECT * FROM memory_prompt_usage " +
            "WHERE submitted_at >= :start AND submitted_at < :end AND included = 1 " +
            "ORDER BY submitted_at DESC, id DESC",
    )
    fun betweenIncluded(start: Long, end: Long): List<MemoryPromptUsageEntity>

    @Query("DELETE FROM memory_prompt_usage")
    fun clear()
}

@Database(
    entities = [
        AgentTextChunkEntity::class,
        ConversationEntity::class,
        ConversationContextCheckpointEntity::class,
        ConversationMessageEntity::class,
        ConversationStateEntity::class,
        ConversationBranchEntity::class,
        ConversationMessageOriginEntity::class,
        ConversationBranchSetupEntity::class,
        BranchSetupReceiptEntity::class,
        ProviderEntity::class,
        ProviderModelEntity::class,
        SkillRegistryEntity::class,
        McpServerEntity::class,
        CharacterEntity::class,
        UserPersonaEntity::class,
        ConversationFolderEntity::class,
        ConversationExtensionEntity::class,
        ConversationArchiveEventEntity::class,
        ConversationArchiveSettingsEntity::class,
        ProjectEntity::class,
        ProjectSubjectBindingEntity::class,
        LearningCandidateEntity::class,
        LearningEvidenceEntity::class,
        LearningRuleEntity::class,
        LearningRuleVersionEntity::class,
        LearningRuleChangeEntity::class,
        LearningFeedbackEntity::class,
        MemoryEntry::class,
        MemoryJob::class,
        MemorySearchToken::class,
        MemoryEntityNode::class,
        MemoryEntityEdge::class,
        MemoryEmbeddingRow::class,
        SkillExperience::class,
        SkillRecipe::class,
        SkillRecipeVersion::class,
        NotebookNote::class,
        NotebookFolder::class,
        NotebookVersion::class,
        NotebookMetadata::class,
        MemoryPromptUsageEntity::class,
        CredentialVaultEntity::class,
        KbDocumentEntity::class,
        KbChunkEntity::class,
        KbTableEntity::class,
        KbTableRowEntity::class,
    ],
    version = DatabaseRegistry.CORE_DB_VERSION,
    exportSchema = true,
)
internal abstract class NexoCoreDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun providerDao(): ProviderDao
    abstract fun skillDao(): SkillDao
    abstract fun mcpServerDao(): McpServerDao
    abstract fun characterDao(): CharacterDao
    abstract fun conversationExtensionDao(): ConversationExtensionDao
    abstract fun projectDao(): ProjectDao
    abstract fun learningDao(): LearningDao
    abstract fun memoryDao(): MemoryAutomationDao
    abstract fun skillEvolutionDao(): SkillEvolutionDao
    abstract fun notebook(): NotebookDao
    abstract fun memoryPromptUsageDao(): MemoryPromptUsageDao
    abstract fun credentialVaultDao(): CredentialVaultDao
    abstract fun knowledgeBaseDao(): KnowledgeBaseDao

    val memoryIndexGate: Mutex = Mutex()

    @Volatile
    var memoryIndexReady: Boolean = false

    companion object {
        const val DATABASE_NAME: String = DatabaseRegistry.CORE_DB_NAME

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `credential_vault_entries` (" +
                        "`id` TEXT NOT NULL, " +
                        "`label` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`host` TEXT NOT NULL, " +
                        "`origin_url` TEXT NOT NULL, " +
                        "`username` TEXT NOT NULL, " +
                        "`encrypted_payload` TEXT NOT NULL, " +
                        "`cookie_count` INTEGER NOT NULL, " +
                        "`notes` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "`last_used_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_credential_vault_entries_host` ON `credential_vault_entries` (`host`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_credential_vault_entries_kind` ON `credential_vault_entries` (`kind`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_credential_vault_entries_host_kind` ON `credential_vault_entries` (`host`, `kind`)")
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `conversation_messages` ADD COLUMN `duration_ms` INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE `conversation_messages` ADD COLUMN `first_text_ms` INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE `conversation_messages` ADD COLUMN `model_name` TEXT DEFAULT NULL")
            }
        }

        val MIGRATION_3_4: Migration = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `kb_documents` (" +
                        "`id` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`source_type` TEXT NOT NULL, " +
                        "`source_uri` TEXT NOT NULL, " +
                        "`mime_type` TEXT NOT NULL, " +
                        "`conversion_mode` TEXT NOT NULL, " +
                        "`tags` TEXT NOT NULL, " +
                        "`markdown_content` TEXT NOT NULL, " +
                        "`char_count` INTEGER NOT NULL, " +
                        "`chunk_count` INTEGER NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_kb_documents_updated_at` ON `kb_documents` (`updated_at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_kb_documents_source_type` ON `kb_documents` (`source_type`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `kb_chunks` (" +
                        "`id` TEXT NOT NULL, " +
                        "`document_id` TEXT NOT NULL, " +
                        "`chunk_index` INTEGER NOT NULL, " +
                        "`heading` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, " +
                        "`tokens_text` TEXT NOT NULL, " +
                        "`embedding_base64` TEXT, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`document_id`) REFERENCES `kb_documents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_kb_chunks_document_id_chunk_index` ON `kb_chunks` (`document_id`, `chunk_index`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `kb_tables` (" +
                        "`id` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL, " +
                        "`columns_json` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_kb_tables_updated_at` ON `kb_tables` (`updated_at`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `kb_table_rows` (" +
                        "`id` TEXT NOT NULL, " +
                        "`table_id` TEXT NOT NULL, " +
                        "`values_json` TEXT NOT NULL, " +
                        "`search_text` TEXT NOT NULL, " +
                        "`created_at` INTEGER NOT NULL, " +
                        "`updated_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`), " +
                        "FOREIGN KEY(`table_id`) REFERENCES `kb_tables`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_kb_table_rows_table_id_updated_at` ON `kb_table_rows` (`table_id`, `updated_at`)")
            }
        }

        val MIGRATION_4_5: Migration = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `model_providers` ADD COLUMN `allow_insecure_http` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_5_6: Migration = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `provider_models` ADD COLUMN `supports_image_editing` INTEGER")
                db.execSQL("ALTER TABLE `provider_models` ADD COLUMN `upstream_provider_name` TEXT")
                db.execSQL("ALTER TABLE `provider_models` ADD COLUMN `upstream_account_count` INTEGER")
                db.execSQL("ALTER TABLE `provider_models` ADD COLUMN `upstream_account_pins_json` TEXT NOT NULL DEFAULT '[]'")
            }
        }

        @Volatile
        private var instance: NexoCoreDatabase? = null
        @Volatile
        private var ownerContext: Context? = null
        @Volatile
        private var ownerDbPath: String? = null

        fun get(context: Context): NexoCoreDatabase {
            DatabaseRegistry.requireAccess(context, DATABASE_NAME)
            val app = context.applicationContext ?: context
            val dbPath = runCatching { app.getDatabasePath(DATABASE_NAME).absolutePath }.getOrNull()
            val existing = instance
            if (existing != null && (ownerContext === app || (dbPath != null && ownerDbPath == dbPath))) return existing
            return synchronized(this) {
                val current = instance
                if (current != null) {
                    if (ownerContext === app || (dbPath != null && ownerDbPath == dbPath)) return@synchronized current
                    runCatching { current.close() }
                    instance = null
                    ownerContext = null
                    ownerDbPath = null
                }
                Room.databaseBuilder(
                    app,
                    NexoCoreDatabase::class.java,
                    DATABASE_NAME,
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                    .addCallback(object : Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            installCoreTriggers(db)
                        }

                        override fun onOpen(db: SupportSQLiteDatabase) {
                            installCoreTriggers(db)
                            LegacyKnowledgeGraphRepair.run(db)
                        }
                    })
                    .build()
                    .also {
                        instance = it
                        ownerContext = app
                        ownerDbPath = dbPath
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
                ownerDbPath = null
            }
        }

        internal fun installCoreTriggers(database: SupportSQLiteDatabase) {
            mapOf(
                "conversation_context_checkpoints" to "conversation_id",
                "conversation_messages" to "id",
                "conversations" to "id",
                "roleplay_characters" to "id",
                "roleplay_user_persona" to "id",
            ).forEach { (table, key) ->
                database.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS ${table}_text_cleanup AFTER DELETE ON $table " +
                        "BEGIN DELETE FROM agent_text_chunks WHERE owner_table = '$table' AND owner_id = OLD.$key; END",
                )
            }
            database.execSQL(
                "CREATE TRIGGER IF NOT EXISTS conversations_cascade_cleanup AFTER DELETE ON conversations " +
                    "BEGIN " +
                    "DELETE FROM conversation_extensions WHERE conversation_id = OLD.id; " +
                    "DELETE FROM conversation_archive_events WHERE conversation_id = OLD.id; " +
                    "DELETE FROM project_subject_bindings WHERE subject_type = 'conversation' AND subject_id = OLD.id; " +
                    "DELETE FROM branch_setup_receipts WHERE conversation_id = OLD.id; " +
                    "END",
            )
        }
    }
}
