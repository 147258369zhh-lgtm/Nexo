package io.github.mangi.nexo.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
@Entity(
    tableName = "conversations",
    indices = [
        Index(value = ["updated_at", "id"]),
        Index(value = ["is_pinned", "updated_at"]),
    ],
)
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    @ColumnInfo(name = "thinking_enabled") val thinkingEnabled: Boolean,
    @ColumnInfo(name = "reasoning_effort", defaultValue = "'default'")
    val reasoningEffort: String = "default",
    @ColumnInfo(name = "history_json") val historyJson: String = "[]",
    @ColumnInfo(name = "applied_runtime_run_ids_json") val appliedRuntimeRunIdsJson: String = "[]",
    @ColumnInfo(name = "roleplay_json", defaultValue = "''") val roleplayJson: String = "",
    @ColumnInfo(name = "revisions_json", defaultValue = "''") val revisionsJson: String = "",
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** 会话最近使用的本地 Model.id；null 表示跟随默认模型。 */
    @ColumnInfo(name = "model_id") val modelId: String? = null,
    @ColumnInfo(name = "is_pinned", defaultValue = "0") val isPinned: Boolean = false,
)

@Serializable
@Entity(
    tableName = "conversation_context_checkpoints",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ConversationContextCheckpointEntity(
    @PrimaryKey
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "history_json") val historyJson: String,
    @ColumnInfo(name = "journal_json", defaultValue = "''") val journalJson: String = "",
)

@Serializable
@Entity(tableName = "conversation_state")
data class ConversationStateEntity(
    @PrimaryKey val id: String = SINGLETON_ID,
    @ColumnInfo(name = "selected_conversation_id") val selectedConversationId: String,
) {
    companion object {
        const val SINGLETON_ID = "main"
    }
}

@Serializable
@Entity(
    tableName = "conversation_messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("conversation_id"),
        Index(value = ["conversation_id", "sort_index"], unique = true),
        Index(value = ["conversation_id", "type", "sort_index"]),
    ],
)
data class ConversationMessageEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "sort_index") val sortIndex: Int,
    val type: String,
    val content: String,
    @ColumnInfo(name = "images_json") val imagesJson: String = "[]",
    @ColumnInfo(name = "is_edited", defaultValue = "0") val isEdited: Boolean = false,
    @ColumnInfo(name = "render_markdown") val renderMarkdown: Boolean? = null,
    @ColumnInfo(name = "context_tokens") val contextTokens: Int? = null,
    @ColumnInfo(name = "input_tokens") val inputTokens: Int? = null,
    @ColumnInfo(name = "output_tokens") val outputTokens: Int? = null,
    @ColumnInfo(name = "reasoning_tokens") val reasoningTokens: Int? = null,
    @ColumnInfo(name = "cached_tokens") val cachedTokens: Int? = null,
    @ColumnInfo(name = "elapsed_seconds") val elapsedSeconds: Int? = null,
    @ColumnInfo(name = "tool_name") val toolName: String? = null,
    @ColumnInfo(name = "tool_status") val toolStatus: String? = null,
    @ColumnInfo(name = "arguments_summary") val argumentsSummary: String? = null,
    @ColumnInfo(name = "result_summary") val resultSummary: String? = null,
    @ColumnInfo(name = "image_count") val imageCount: Int = 0,
    @ColumnInfo(name = "tools_json") val toolsJson: String = "[]",
    @ColumnInfo(name = "content_parts_json", defaultValue = "'[]'") val contentPartsJson: String = "[]",
    @ColumnInfo(name = "prompt_optimized_content") val promptOptimizedContent: String? = null,
    @ColumnInfo(name = "prompt_optimization_attempted", defaultValue = "0") val promptOptimizationAttempted: Boolean = false,
    @ColumnInfo(name = "prompt_optimization_pending_run_id") val promptOptimizationPendingRunId: String? = null,
    @ColumnInfo(name = "duration_ms") val durationMs: Long? = null,
    @ColumnInfo(name = "first_text_ms") val firstTextMs: Long? = null,
    @ColumnInfo(name = "model_name") val modelName: String? = null,
)

/** 分支的真实父关系与来源身份分开保存；删除父会话不会删除后代或伪造新父节点。 */
@Serializable
@Entity(
    tableName = "conversation_branches",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["parent_conversation_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [Index("family_id"), Index("parent_conversation_id")],
)
data class ConversationBranchEntity(
    @PrimaryKey @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "family_id") val familyId: String,
    @ColumnInfo(name = "parent_conversation_id") val parentConversationId: String? = null,
    @ColumnInfo(name = "source_conversation_id") val sourceConversationId: String? = null,
    @ColumnInfo(name = "source_message_id") val sourceMessageId: String? = null,
    @ColumnInfo(name = "source_sort_index") val sourceSortIndex: Int? = null,
    @ColumnInfo(name = "history_mode") val historyMode: String = "journal",
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Serializable
@Entity(
    tableName = "conversation_message_origins",
    foreignKeys = [
        ForeignKey(
            entity = ConversationMessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("conversation_id")],
)
data class ConversationMessageOriginEntity(
    @PrimaryKey @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "source_conversation_id") val sourceConversationId: String,
    @ColumnInfo(name = "source_message_id") val sourceMessageId: String,
    @ColumnInfo(name = "source_sort_index") val sourceSortIndex: Int,
)

/** 与分支一起提交的配置快照；按 scope 记录回执使重试不会覆盖用户后续修改。 */
@Serializable
@Entity(
    tableName = "conversation_branch_setups",
    foreignKeys = [
        ForeignKey(
            entity = ConversationBranchEntity::class,
            parentColumns = ["conversation_id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["setup_id"], unique = true),
        Index(value = ["completed_at", "created_at"]),
    ],
)
data class ConversationBranchSetupEntity(
    @PrimaryKey @ColumnInfo(name = "conversation_id") val conversationId: String,
    @ColumnInfo(name = "setup_id") val setupId: String,
    @ColumnInfo(name = "folder_id") val folderId: String? = null,
    @ColumnInfo(name = "context_window") val contextWindow: Int? = null,
    @ColumnInfo(name = "project_id") val projectId: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "completed_at") val completedAt: Long? = null,
    @ColumnInfo(name = "completion_mode") val completionMode: String? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
)
