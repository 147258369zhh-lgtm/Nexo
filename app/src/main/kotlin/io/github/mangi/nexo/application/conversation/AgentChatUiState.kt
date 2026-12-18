package io.github.mangi.nexo.application.conversation

import androidx.compose.runtime.Immutable
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.agent.roleplay.RoleplayMessageState
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.kernel.api.ContentPart

@Immutable
internal data class AgentChatUiState(
    val messages: List<AgentChatMessageUi>,
    val history: List<ConversationMessage> = emptyList(),
    // 完整脱敏历史独立于模型投影；摘要替换 history 时不覆盖 journal。
    val journal: List<ConversationMessage> = emptyList(),
    val input: String,
    val isStreaming: Boolean,
    val isCompacting: Boolean = false,
    val thinkingEnabled: Boolean,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.fromLegacy(thinkingEnabled),
    val availableReasoningEfforts: List<ReasoningEffort> = emptyList(),
    val pendingImages: List<PendingImageUi> = emptyList(),
    val pendingFileReferences: List<PendingFileReferenceUi> = emptyList(),
    val queuedMessages: List<QueuedMessageUi> = emptyList(),
    val inputSyncVersion: Int = 0,
    val focusInputOnSync: Boolean = true,
    val appliedRuntimeRunIds: List<String> = emptyList(),
    val messageEdit: MessageEditUiState? = null,
    val roleplay: RoleplayBinding? = null,
    val roleplayMessages: RoleplayMessageState = RoleplayMessageState(),
    /** 窗口外但参与正文修订的同批消息原文；仅按需加载，不写入会话元数据。 */
    val roleplayOriginalContents: Map<String, String> = emptyMap(),
    /** 会话最近一次发送使用的本地 Model.id；null 表示尚未绑定，跟随默认模型。 */
    val modelId: String? = null,
    /** 未打开的会话仅保留侧栏预览，不能把占位状态写回消息和上下文。 */
    val isConversationLoaded: Boolean = true,
    val workflowMode: WorkflowMode = WorkflowMode.CHAT,
    /** Per-conversation composer selection; each queued turn snapshots it before dispatch. */
    val selectedSkillIds: List<String> = emptyList(),
    /** 当前展示窗口首条消息的持久化 sort_index，保存只更新这一位置之后的后缀。 */
    val messageStartIndex: Int = 0,
    val hasEarlierMessages: Boolean = false,
    val conversationCharacterName: String? = null,
    val conversationCharacterAvatarPath: String? = null,
) {
    val canCompactContext: Boolean get() = !isStreaming && messageEdit == null && history.any {
        !it.contextSummary && (it.role == "assistant" || it.role == "tool")
    }
}

@Immutable
sealed interface AgentChatMessageUi {
    val id: String
}

@Immutable
data class UserMessageUi(
    override val id: String,
    val content: String,
    val images: List<String> = emptyList(),
    val isEdited: Boolean = false,
    val promptOptimizedContent: String? = null,
    val promptOptimizationAttempted: Boolean = false,
    val promptOptimizationPendingRunId: String? = null,
) : AgentChatMessageUi {
    val sentOptimizedPrompt: String?
        get() = promptOptimizedContent.takeIf { promptOptimizationPendingRunId == null }
}

@Immutable
data class AgentMessageUi(
    override val id: String,
    val content: String,
    val isStreaming: Boolean = false,
    val renderMarkdown: Boolean = true,
    val usage: TokenUsageUi? = null,
    val characterEditable: Boolean = false,
    val candidateCount: Int = 1,
    val selectedCandidate: Int = 0,
    /** 仅当前内存会话展示，不进入消息存储、归档与导出。 */
    val searchSuggestionsHtml: List<String> = emptyList(),
    /** Structured live content from Chat, Meeting or Host; content remains the durable fallback. */
    val contentParts: List<ContentPart> = emptyList(),
    /** Total elapsed generation time for this reply in milliseconds. */
    val durationMs: Long? = null,
    /** Time from request start to first visible text token in milliseconds. */
    val firstTextMs: Long? = null,
    /** Optional model identifier/display name that produced this reply. */
    val modelName: String? = null,
    /** Upstream gateway route label (e.g. WorkBuddy(主号) or TRAE CN) when routed through Magpie. */
    val upstreamRoute: String? = null,
) : AgentChatMessageUi {
    /** Average output speed (tokens/sec), preferring decode duration when valid. */
    val tokensPerSec: Double?
        get() {
            val out = usage?.outputTokens?.takeIf { it > 0 } ?: return null
            val total = durationMs?.takeIf { it > 0L } ?: return null
            val decodeMs = firstTextMs
                ?.takeIf { it in 1L until total && (total - it) >= 200L }
                ?.let { total - it }
                ?: total
            return (out * 1000.0) / decodeMs.toDouble()
        }
}

enum class SystemNoticeCode(val wireValue: String) {
    Stopped("stopped"),
    EmptyResult("empty_result"),
    RuntimeFailed("runtime_failed"),
    ModelRetry("model_retry"),
    ContextCompaction("context_compaction"),
    AccessibilityWaiting("accessibility_wait"),
    Interrupted("interrupted");

    companion object {
        fun fromWireValue(value: String): SystemNoticeCode? = entries.firstOrNull {
            it.wireValue == value
        }
    }
}

/** Nexo 自己生成的消息只保存稳定状态码，展示时再按当前语言解析。 */
@Immutable
data class SystemNoticeMessageUi(
    override val id: String,
    val code: SystemNoticeCode,
    val detail: String? = null,
    val contextTokens: Int? = null,
    /** 仅运行期存在的进行中标记，不随消息持久化；恢复的历史通知始终视为已结束。 */
    val running: Boolean = false,
    val compactionSummary: String? = null,
) : AgentChatMessageUi

@Immutable
data class TokenUsageUi(
    val contextTokens: Int? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val reasoningTokens: Int? = null,
    val cachedTokens: Int? = null,
) {
    val isEmpty: Boolean
        get() = contextTokens == null &&
            inputTokens == null &&
            outputTokens == null &&
            reasoningTokens == null &&
            cachedTokens == null
}

@Immutable
data class ThinkingMessageUi(
    override val id: String,
    val content: String,
    val isStreaming: Boolean,
    val elapsedSeconds: Int? = null,
    val collapsed: Boolean = false,
) : AgentChatMessageUi

/**
 * 首页的 Run trace 入口卡片：展示 Agent 当前可调用的能力分组。
 */
@Immutable
data class RunTraceMessageUi(
    override val id: String,
    val capabilities: List<CapabilityUi>,
) : AgentChatMessageUi

@Immutable
data class CapabilityUi(
    val title: String,
    val items: List<String>,
)

/**
 * 工具调用摘要：出现在消息流中，显示当前/最近一步调用了哪些工具。
 */
@Immutable
data class ToolSummaryMessageUi(
    override val id: String,
    val tools: List<String>,
) : AgentChatMessageUi

@Immutable
data class ToolActivityMessageUi(
    override val id: String,
    val toolName: String,
    val status: ToolActivityStatusUi,
    val argumentsSummary: String,
    val command: String? = null,
    val resultSummary: String? = null,
    val imageCount: Int = 0,
    val executionItemId: String? = null,
) : AgentChatMessageUi

enum class ToolActivityStatusUi {
    Running,
    Success,
    Failed,
    Unknown,
}

/**
 * 建议语 chip 行。
 */
@Immutable
data class SuggestionChipsMessageUi(
    override val id: String,
    val prompts: List<String>,
) : AgentChatMessageUi

typealias PendingImageUi = io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft
typealias PendingFileReferenceUi = io.github.zhh_lgtm.nexo.kernel.api.PendingFileReferenceDraft

@Immutable
internal data class QueuedMessageUi(
    val id: String,
    val content: String,
    val pendingImages: List<PendingImageUi> = emptyList(),
    val pendingFileReferences: List<PendingFileReferenceUi> = emptyList(),
    val immediateInterrupt: Boolean = false,
    val selectedSkillIds: List<String> = emptyList(),
    val sourcePluginIds: Set<String> = emptySet(),
    val sourcePluginRequestIds: Set<String> = emptySet(),
)

@Immutable
data class MessageEditUiState(
    val targetMessageId: String,
    val previousInput: String,
    val previousImages: List<PendingImageUi>,
    val previousFileReferences: List<PendingFileReferenceUi>,
    val hasLaterTurns: Boolean,
    val preserveFollowingMessages: Boolean = false,
)
