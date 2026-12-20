package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.repository.ConversationDraftRepository

import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.data.model.ReasoningEffort
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 只在事务提交后推进保存基线，不持有输入草稿、待发送图片等临时 UI 状态。 */
internal class AgentConversationPersistence(initial: AgentConversationStore.Snapshot? = null) {
    private val mutex = Mutex()
    private val hasBaseline = initial != null
    // 未对齐的会话不进入基线，首次保存按新会话整段写入，重排 sort_index。
    private var saved = initial?.let { snapshot -> project(snapshot, emptyMap()) - snapshot.unalignedConversationIds }.orEmpty()
    // 跟踪 UI 已知会话集合，避免盲删后台任务（如 Proactive / 定时摘要）直接写入 Room 的新会话。
    private var knownIds: Set<String> = initial?.conversationsById?.keys.orEmpty()

    suspend fun save(context: Context, snapshot: AgentConversationStore.Snapshot) = mutex.withLock {
        val current = project(snapshot, saved)
        val explicitDeleted = if (hasBaseline || knownIds.isNotEmpty() || snapshot.deletedConversationIds.isNotEmpty()) {
            (knownIds - current.keys) + snapshot.deletedConversationIds
        } else {
            null
        }
        // Retire recovery markers before deleting a room row, so a crash cannot resurrect it.
        for (id in explicitDeleted.orEmpty()) {
            if (id.startsWith("draft-")) ConversationDraftRepository.get(context).untrackPending(id).await()
        }
        AgentConversationStore.saveChanges(
            context = context,
            selectedConversationId = snapshot.selectedConversationId,
            current = current,
            previous = saved,
            branchDrafts = snapshot.branchDrafts,
            deletedConversationIds = explicitDeleted,
        )
        for (id in current.keys) {
            if (id.startsWith("draft-") && id !in knownIds) {
                ConversationDraftRepository.get(context).untrackPending(id).await()
            }
        }
        saved = current
        knownIds = current.keys
    }

    suspend fun adoptConversation(
        id: String,
        state: AgentChatUiState,
        title: String,
        updatedAt: Long,
        isPinned: Boolean = false,
        shouldAdopt: () -> Boolean = { true },
    ): Boolean = mutex.withLock {
        // Acquiring the mutex can suspend; validate the window after acquiring it.
        currentCoroutineContext().ensureActive()
        if (!shouldAdopt()) return@withLock false
        saved = saved + (id to Content(state, title, updatedAt, isPinned))
        knownIds = knownIds + id
        true
    }

    suspend fun forgetConversation(id: String) = mutex.withLock {
        saved = saved - id
        knownIds = knownIds - id
    }

    private fun project(snapshot: AgentConversationStore.Snapshot, baseline: Map<String, Content>): Map<String, Content> =
        snapshot.conversationsById.mapValues { (id, state) ->
            val title = snapshot.titles[id].orEmpty()
            val updatedAt = snapshot.updatedAt[id] ?: 0L
            val pinned = id in snapshot.pinnedIds
            baseline[id]?.takeIf { it.represents(state, title, updatedAt, pinned) }
                ?: Content(state, title, updatedAt, pinned)
        }

    internal data class Content(
        override val title: String,
        override val updatedAt: Long,
        override val isPinned: Boolean,
        val reasoningEffort: ReasoningEffort,
        val appliedRuntimeRunIds: List<String>,
        val roleplay: RoleplayBinding?,
        val roleplayMessages: RoleplayMessageState,
        val modelId: String?,
        val messages: List<AgentChatMessageUi>,
        val history: List<ConversationMessage>,
        val journal: List<ConversationMessage>,
        val queuedMessages: List<QueuedMessageUi>,
        override val isConversationLoaded: Boolean,
        val messageStartIndex: Int,
    ) : ConversationSaveState {
        constructor(
            state: AgentChatUiState,
            title: String,
            updatedAt: Long,
            isPinned: Boolean = false,
        ) : this(
            title, updatedAt, isPinned, state.reasoningEffort, state.appliedRuntimeRunIds,
            state.roleplay, state.roleplayMessages,
            state.modelId, state.messages, state.history, state.journal.ifEmpty { state.history },
            state.queuedMessages,
            state.isConversationLoaded, state.messageStartIndex,
        )

        // Only reuse the exact persisted projection. Ignore composer drafts without retaining them.
        fun represents(state: AgentChatUiState, title: String, updatedAt: Long, pinned: Boolean): Boolean =
            this.title == title && this.updatedAt == updatedAt && isPinned == pinned &&
                reasoningEffort == state.reasoningEffort && appliedRuntimeRunIds === state.appliedRuntimeRunIds &&
                roleplay == state.roleplay && roleplayMessages == state.roleplayMessages && modelId == state.modelId &&
                messages === state.messages && history === state.history && journal === state.journal.ifEmpty { state.history } &&
                queuedMessages === state.queuedMessages &&
                isConversationLoaded == state.isConversationLoaded && messageStartIndex == state.messageStartIndex

        fun sameMetadata(other: Content): Boolean =
            title == other.title && updatedAt == other.updatedAt && isPinned == other.isPinned &&
                reasoningEffort == other.reasoningEffort &&
                appliedRuntimeRunIds == other.appliedRuntimeRunIds && roleplay == other.roleplay &&
                roleplayMessages == other.roleplayMessages && modelId == other.modelId
    }
}
