package io.github.mangi.nexo.data.db

import androidx.room.ColumnInfo

data class ConversationMetadata(
    val id: String,
    val title: String,
    @ColumnInfo(name = "thinking_enabled") val thinkingEnabled: Boolean,
    @ColumnInfo(name = "reasoning_effort") val reasoningEffort: String,
    @ColumnInfo(name = "applied_runtime_run_ids_json") val appliedRuntimeRunIdsJson: String,
    @ColumnInfo(name = "roleplay_json") val roleplayJson: String = "",
    @ColumnInfo(name = "revisions_json") val revisionsJson: String = "",
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "model_id") val modelId: String? = null,
    @ColumnInfo(name = "is_pinned") val isPinned: Boolean = false,
)

data class ConversationRoleplayRow(val id: String, @ColumnInfo(name = "roleplay_json") val roleplayJson: String)

/** 会话侧栏只读取定长预览，不读取上下文、角色卡与修订正文。 */
data class ConversationIndexRow(
    val id: String,
    val title: String,
    @ColumnInfo(name = "reasoning_effort") val reasoningEffort: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "model_id") val modelId: String?,
    @ColumnInfo(name = "message_id") val messageId: String?,
    @ColumnInfo(name = "message_type") val messageType: String?,
    @ColumnInfo(name = "message_preview") val messagePreview: String?,
    @ColumnInfo(name = "tool_name") val toolName: String?,
    @ColumnInfo(name = "has_roleplay") val hasRoleplay: Boolean,
    @ColumnInfo(name = "is_pinned") val isPinned: Boolean = false,
)

data class ConversationIdentity(
    val id: String,
    val title: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "is_pinned") val isPinned: Boolean = false,
)

data class ConversationMessageContent(val id: String, val content: String)

data class StoryConversationRow(
    val id: String,
    val title: String,
    @ColumnInfo(name = "roleplay_json") val roleplayJson: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

/** 分叉点校验只读身份与类型，不提前装载正文/图片或工具参数。 */
data class ConversationBranchPoint(
    val id: String,
    @ColumnInfo(name = "sort_index") val sortIndex: Int,
    val type: String,
)

data class ConversationQuestionIndexRow(val id: String, val label: String)

data class ConversationMessageCountRow(
    val conversationId: String,
    val messageCount: Int,
)

/** Search reads one message at a time to bound the retained payload. */
data class ConversationSearchRow(
    @ColumnInfo(name = "row_id") val rowId: Long,
    val id: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    val type: String,
    val content: String,
    @ColumnInfo(name = "tool_name") val toolName: String?,
    @ColumnInfo(name = "arguments_summary") val argumentsSummary: String?,
    @ColumnInfo(name = "result_summary") val resultSummary: String?,
    @ColumnInfo(name = "tools_json") val toolsJson: String,
)
