package io.github.mangi.nexo.ui.app

import android.content.Context
import io.github.mangi.nexo.application.conversation.AgentChatUiState
import io.github.mangi.nexo.application.conversation.AgentConversationPersistence
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.application.conversation.ChatSnapshotQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Serializes snapshots and their durability receipts; importing a backup gates older snapshots. */
internal class ConversationSaveQueue(
    private val context: Context,
    private val scope: CoroutineScope,
    initial: AgentConversationStore.Snapshot,
) {
    private val queue = ChatSnapshotQueue(scope, Dispatchers.IO, AgentConversationPersistence(initial)) { failure ->
        AndroidAgentLogger.error("Agent conversation persistence failed: type=${failure.safeLogType()}")
    }

    suspend fun awaitPending() = queue.awaitPending()

    fun pauseForRestore(): Job? = queue.pauseForRestore()

    fun replaceRestoreBaseline(snapshot: AgentConversationStore.Snapshot) =
        queue.replaceRestoreBaseline { AgentConversationPersistence(snapshot) }

    fun resumeAfterRestore() = queue.resumeAfterRestore()

    suspend fun adoptConversation(id: String, state: AgentChatUiState, title: String, updatedAt: Long,
        isPinned: Boolean, shouldAdopt: () -> Boolean = { true }): Boolean =
        queue.currentWriter().adoptConversation(id, state, title, updatedAt, isPinned, shouldAdopt)

    suspend fun forgetConversation(id: String) = queue.currentWriter().forgetConversation(id)

    fun enqueue(snapshot: AgentConversationStore.Snapshot, afterCommit: (() -> Unit)?, releaseWindows: suspend (Map<String, AgentChatUiState>) -> Unit): Deferred<Boolean> =
        queue.enqueue(save = { it.save(context, snapshot) }) {
            afterCommit?.invoke()
            // Only loaded snapshots can retain a history window. Filter on the writer dispatcher.
            val loaded = snapshot.conversationsById.filterValues(AgentChatUiState::isConversationLoaded)
            scope.launch(Dispatchers.Main.immediate) { releaseWindows(loaded) }
        }
}
