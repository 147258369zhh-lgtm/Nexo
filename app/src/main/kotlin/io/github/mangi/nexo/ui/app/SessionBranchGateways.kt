package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.runtime.AgentConversationIdentity
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.application.conversation.ConversationBranchLink
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.CharacterMemoryRepository
import io.github.mangi.nexo.data.repository.ConversationBranchSetupCoordinator
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.conversations.ConversationExtensionSnapshot
import io.github.mangi.nexo.fork.conversations.ConversationFolder
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.ui.chat.ChatConversationLoading
import io.github.zhh_lgtm.nexo.ui.chat.ConversationHistoryLoadState
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

internal data class SessionBranchUiState(
    val selectedConversationId: String? = null,
    val activeConversation: AgentChatHomeUiState = emptyChatState(false),
    val isLoadingConversation: Boolean = false,
    val conversationLoadFailed: Boolean = false,
    val historyLoadState: ConversationHistoryLoadState = ConversationHistoryLoadState.Idle,
    val isCreatingBranch: Boolean = false,
    val canCancelBranch: Boolean = false,
    val branchPhaseRes: Int = R.string.branch_stage_save_source,
    val folders: List<ConversationFolderUi> = emptyList(),
    val hasPendingDeletes: Boolean = false,
)

internal interface ConversationSnapshotPersister {
    suspend fun awaitPending()
    fun pauseForRestore(): Job?
    fun replaceRestoreBaseline(snapshot: AgentConversationStore.Snapshot)
    fun resumeAfterRestore()
    suspend fun adoptConversation(
        id: String,
        state: AgentChatHomeUiState,
        title: String,
        updatedAt: Long,
        isPinned: Boolean,
        shouldAdopt: () -> Boolean = { true },
    ): Boolean
    suspend fun forgetConversation(id: String)
    fun enqueue(
        snapshot: AgentConversationStore.Snapshot,
        afterCommit: (() -> Unit)?,
        releaseWindows: suspend (Map<String, AgentChatHomeUiState>) -> Unit,
    ): Deferred<Boolean>
}

internal class AndroidConversationSnapshotPersister(
    private val saveQueue: ConversationSaveQueue,
) : ConversationSnapshotPersister {
    override suspend fun awaitPending() { saveQueue.awaitPending() }
    override fun pauseForRestore(): Job? = saveQueue.pauseForRestore()
    override fun replaceRestoreBaseline(snapshot: AgentConversationStore.Snapshot) = saveQueue.replaceRestoreBaseline(snapshot)
    override fun resumeAfterRestore() = saveQueue.resumeAfterRestore()
    override suspend fun adoptConversation(
        id: String,
        state: AgentChatHomeUiState,
        title: String,
        updatedAt: Long,
        isPinned: Boolean,
        shouldAdopt: () -> Boolean,
    ): Boolean = saveQueue.adoptConversation(id, state, title, updatedAt, isPinned, shouldAdopt)
    override suspend fun forgetConversation(id: String) = saveQueue.forgetConversation(id)
    override fun enqueue(
        snapshot: AgentConversationStore.Snapshot,
        afterCommit: (() -> Unit)?,
        releaseWindows: suspend (Map<String, AgentChatHomeUiState>) -> Unit,
    ): Deferred<Boolean> = saveQueue.enqueue(snapshot, afterCommit, releaseWindows)
}

internal interface SessionBranchStorage {
    fun hasPendingInput(id: String): Boolean = false
    fun trackPending(id: String) = Unit
    fun untrackPending(id: String) = Unit
    suspend fun ensureExtensions(ids: Collection<String>, defaultLastActiveAt: Long, lastActiveAt: (String) -> Long?)
    fun observeExtensions(): Flow<ConversationExtensionSnapshot>
    fun observeBranchLinks(): Flow<List<ConversationBranchLink>>
    suspend fun touchConversation(conversationId: String)
    suspend fun recordMessageActivity(conversationId: String, now: Long)
    suspend fun createFolder(name: String, parentId: String?): String
    suspend fun renameFolder(folder: ConversationFolder, name: String)
    suspend fun setFolderPinned(folderId: String, pinned: Boolean)
    suspend fun moveConversation(conversationId: String, folderId: String?)
    suspend fun moveFolder(folderId: String, parentId: String?)
    suspend fun deleteFolder(folderId: String)
    suspend fun loadConversation(conversationId: String): AgentChatHomeUiState?
    suspend fun loadWorkflowMode(conversationId: String): WorkflowMode
    suspend fun loadEarlierMessages(conversationId: String, before: Int): AgentConversationStore.MessagePage
    suspend fun loadRecentMessages(conversationId: String): AgentConversationStore.MessagePage
    suspend fun loadRoleplayMessageContents(conversationId: String, ids: Set<String>): Map<String, String>
    suspend fun loadBranchSource(conversationId: String, messageId: String): AgentConversationStore.BranchSource
    suspend fun planBranch(
        sourceId: String,
        source: AgentChatHomeUiState,
        stored: AgentConversationStore.BranchSource,
        messageId: String,
    ): AgentConversationBranchPlanner.Plan
    suspend fun ensureBranchSetup(conversationId: String): Boolean
    fun bindNewConversationDefault(conversationId: String): Boolean
    fun unbindPrompt(conversationId: String): Boolean
    fun requestRemoveBrowserSession(conversationId: String)
    suspend fun cleanupDeletedConversation(conversationId: String)
    suspend fun loadBackupSnapshot(): AgentConversationStore.Snapshot
    fun unnamedTitle(): String
    fun branchTitleFrom(sourceTitle: String): String
    fun unavailableModelNotice(displayName: String): String
    fun showToastRes(resId: Int, long: Boolean = true)
    fun showToastText(text: String, long: Boolean = false)
}

internal class AndroidSessionBranchStorage(private val appContext: Context) : SessionBranchStorage {
    private val drafts get() = ConversationDraftRepository.get(appContext)
    override fun hasPendingInput(id: String) = drafts.hasPendingInput(ConversationSubject.chat(id))
    override fun trackPending(id: String) { drafts.trackPending(id) }
    override fun untrackPending(id: String) { drafts.untrackPending(id) }
    override suspend fun ensureExtensions(
        ids: Collection<String>,
        defaultLastActiveAt: Long,
        lastActiveAt: (String) -> Long?,
    ) = ConversationExtensionRepository.ensureConversations(
        context = appContext,
        conversationIds = ids,
        defaultLastActiveAt = defaultLastActiveAt,
        lastActiveAt = lastActiveAt,
    )

    override fun observeExtensions(): Flow<ConversationExtensionSnapshot> =
        ConversationExtensionRepository.snapshot(appContext)

    override fun observeBranchLinks(): Flow<List<ConversationBranchLink>> =
        AgentConversationStore.observeBranchLinks(appContext)

    override suspend fun touchConversation(conversationId: String) =
        ConversationExtensionRepository.touchConversation(appContext, conversationId)

    override suspend fun recordMessageActivity(conversationId: String, now: Long) =
        ConversationExtensionRepository.recordMessageActivity(appContext, conversationId, now)

    override suspend fun createFolder(name: String, parentId: String?): String =
        ConversationExtensionRepository.createFolder(appContext, name, parentId = parentId)

    override suspend fun renameFolder(folder: ConversationFolder, name: String) =
        ConversationExtensionRepository.renameFolder(appContext, folder, name)

    override suspend fun setFolderPinned(folderId: String, pinned: Boolean) =
        ConversationExtensionRepository.setFolderPinned(appContext, folderId, pinned)

    override suspend fun moveConversation(conversationId: String, folderId: String?) =
        ConversationExtensionRepository.moveConversation(appContext, conversationId, folderId)

    override suspend fun moveFolder(folderId: String, parentId: String?) =
        ConversationExtensionRepository.moveFolder(appContext, folderId, parentId)

    override suspend fun deleteFolder(folderId: String) =
        ConversationExtensionRepository.deleteFolder(appContext, folderId)

    override suspend fun loadConversation(conversationId: String): AgentChatHomeUiState? =
        AgentConversationStore.loadConversation(appContext, conversationId)

    override suspend fun loadWorkflowMode(conversationId: String): WorkflowMode =
        GoalPlanNotepadStore.get(appContext).snapshot(conversationId).mode

    override suspend fun loadEarlierMessages(conversationId: String, before: Int) =
        AgentConversationStore.loadEarlierMessages(appContext, conversationId, before)

    override suspend fun loadRecentMessages(conversationId: String) =
        AgentConversationStore.loadRecentMessages(appContext, conversationId)

    override suspend fun loadRoleplayMessageContents(conversationId: String, ids: Set<String>) =
        AgentConversationStore.loadRoleplayMessageContents(appContext, conversationId, ids)

    override suspend fun loadBranchSource(conversationId: String, messageId: String) =
        AgentConversationStore.loadBranchSource(appContext, conversationId, messageId)

    override suspend fun planBranch(
        sourceId: String,
        source: AgentChatHomeUiState,
        stored: AgentConversationStore.BranchSource,
        messageId: String,
    ): AgentConversationBranchPlanner.Plan {
        val planned = withContext(Dispatchers.Default) {
            AgentConversationBranchPlanner.create(
                sourceId, source, stored.positions, messageId, stored.node, verifiedPrefix = stored.verifiedPrefix,
            )
        }
        val setup = ConversationBranchSetupCoordinator.capture(
            appContext, sourceId, planned.draft.node.conversationId, planned.draft.node.createdAt,
        )
        return planned.copy(draft = planned.draft.copy(setup = setup))
    }

    override suspend fun ensureBranchSetup(conversationId: String): Boolean =
        ConversationBranchSetupCoordinator.ensure(appContext, conversationId)

    override fun bindNewConversationDefault(conversationId: String): Boolean =
        PromptInjectionStore.bindNewConversationDefault(conversationId)

    override fun unbindPrompt(conversationId: String): Boolean =
        PromptInjectionStore.unbind(PromptTarget.conversation(conversationId))

    override fun requestRemoveBrowserSession(conversationId: String) =
        appBrowserSessions.requestRemove(conversationId)

    override suspend fun cleanupDeletedConversation(conversationId: String) {
        if (!unbindPrompt(conversationId)) {
            AndroidAgentLogger.warn("Conversation prompt binding cleanup failed")
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            io.github.mangi.nexo.data.repository.NexoArtifactLedger(appContext).removeConversation(conversationId)
        }
        ConversationDraftRepository.get(appContext).remove(ConversationSubject.chat(conversationId))
        ConversationBranchSetupCoordinator.cleanDeleted(appContext, conversationId)
        CharacterMemoryRepository.discard(appContext, CharacterMemoryRepository.storyKey(conversationId))
        io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore.get(appContext).deleteScope(conversationId)
    }

    override suspend fun loadBackupSnapshot(): AgentConversationStore.Snapshot {
        try {
            ConversationBranchSetupCoordinator.recoverPending(appContext)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Imported branch settings recovery unavailable: type=${failure.safeLogType()}")
        }
        return AgentConversationStore.loadForUi(appContext)
    }

    override fun unnamedTitle(): String = appContext.getString(R.string.conversation_unnamed)

    override fun branchTitleFrom(sourceTitle: String): String =
        appContext.getString(R.string.branch_title_from, sourceTitle)

    override fun unavailableModelNotice(displayName: String): String =
        appContext.getString(R.string.conversation_model_unavailable, displayName)

    override fun showToastRes(resId: Int, long: Boolean) {
        NexoNotice.show(appContext, resId, if (long) NexoNotice.LONG else NexoNotice.SHORT)
    }

    override fun showToastText(text: String, long: Boolean) {
        NexoNotice.show(appContext, text, if (long) NexoNotice.LONG else NexoNotice.SHORT)
    }
}

internal data class ConversationHistorySource(
    val state: AgentChatHomeUiState,
    val title: String,
    val updatedAt: Long,
)

internal class ConversationMessageWindowHost(
    private val storage: SessionBranchStorage,
    private val persister: ConversationSnapshotPersister,
    private val readConversation: (String) -> AgentChatHomeUiState?,
    private val readTitle: (String) -> String,
    private val readUpdatedAt: (String) -> Long,
    private val isPinned: (String) -> Boolean,
    private val flushChangesAction: suspend () -> Boolean,
    private val applyWindow: (String, AgentChatHomeUiState) -> Unit,
) : ChatConversationLoading.PageHost<ConversationHistorySource, AgentConversationStore.MessagePage, AgentChatHomeUiState> {
    override fun capture(conversationId: String): ConversationHistorySource? = readConversation(conversationId)?.let { state ->
        ConversationHistorySource(state, readTitle(conversationId), readUpdatedAt(conversationId))
    }

    override suspend fun flushChanges(): Boolean = flushChangesAction()

    override suspend fun readPage(
        conversationId: String,
        source: ConversationHistorySource,
        direction: ChatConversationLoading.Direction,
    ): AgentConversationStore.MessagePage = when (direction) {
        ChatConversationLoading.Direction.Earlier ->
            storage.loadEarlierMessages(conversationId, source.state.messageStartIndex)
        ChatConversationLoading.Direction.Latest -> storage.loadRecentMessages(conversationId)
    }

    override suspend fun prependWhileStreaming(
        conversationId: String,
        source: ConversationHistorySource,
        page: AgentConversationStore.MessagePage,
        isCurrent: () -> Boolean,
    ) {
        val saved = source.state
        if (page.startIndex + page.messages.size != saved.messageStartIndex) return
        fun latestWindow(): AgentChatHomeUiState? {
            if (!isCurrent()) return null
            val latest = readConversation(conversationId) ?: return null
            if (!latest.isConversationLoaded || latest.messageEdit != null ||
                latest.messageStartIndex != saved.messageStartIndex ||
                latest.messages.firstOrNull()?.id != saved.messages.firstOrNull()?.id ||
                latest.roleplay != saved.roleplay || latest.roleplayMessages != saved.roleplayMessages
            ) return null
            return RoleplayConversationReducer.decorate(
                latest.copy(
                    messages = page.messages + latest.messages,
                    messageStartIndex = page.startIndex,
                    hasEarlierMessages = page.hasEarlierMessages,
                ),
            )
        }
        val window = latestWindow() ?: return
        val ids = RoleplayConversationReducer.requiredOriginalContentIds(window)
        if (ids.isEmpty()) {
            applyWindow(conversationId, window)
        } else {
            val originals = storage.loadRoleplayMessageContents(conversationId, ids)
            // Re-read the tail after the suspension. Leave the persisted baseline unchanged.
            val refreshed = latestWindow() ?: return
            applyWindow(conversationId, refreshed.copy(roleplayOriginalContents = originals))
        }
    }

    override fun stillMatches(conversationId: String, source: ConversationHistorySource): Boolean =
        readConversation(conversationId)?.canReplaceMessageWindowOf(source.state) == true

    override suspend fun prepareWindow(
        conversationId: String,
        source: ConversationHistorySource,
        page: AgentConversationStore.MessagePage,
        direction: ChatConversationLoading.Direction,
    ): AgentChatHomeUiState {
        val state = source.state
        val window = RoleplayConversationReducer.decorate(
            state.copy(
                messages = if (direction == ChatConversationLoading.Direction.Earlier) page.messages + state.messages else page.messages,
                messageStartIndex = page.startIndex,
                hasEarlierMessages = page.hasEarlierMessages,
            ),
        )
        return window.copy(
            roleplayOriginalContents = storage.loadRoleplayMessageContents(
                conversationId, RoleplayConversationReducer.requiredOriginalContentIds(window),
            ),
        )
    }

    override suspend fun adoptWindow(
        conversationId: String,
        source: ConversationHistorySource,
        window: AgentChatHomeUiState,
        isCurrent: () -> Boolean,
    ): Boolean = persister.adoptConversation(
        conversationId, window, source.title, source.updatedAt, isPinned(conversationId), isCurrent,
    )

    override fun showWindow(conversationId: String, window: AgentChatHomeUiState) = applyWindow(conversationId, window)
}

internal const val MAX_TITLE_CHARS = 24
internal const val LEGACY_STOPPED_ERROR = "已停止"
internal const val SYNTHETIC_STATUS_STOPPED = "nexo_status:stopped"

internal fun emptyChatState(thinkingEnabled: Boolean): AgentChatHomeUiState =
    AgentChatHomeUiState(
        workflowMode = io.github.zhh_lgtm.nexo.application.api.WorkflowMode.CHAT,
        messages = emptyList(),
        history = emptyList(),
        journal = emptyList(),
        input = "",
        isStreaming = false,
        thinkingEnabled = thinkingEnabled,
    )

internal fun newConversationId(): String = "conv-${UUID.randomUUID()}"

internal fun AgentChatHomeUiState.canReplaceMessageWindowOf(saved: AgentChatHomeUiState): Boolean =
    isConversationLoaded && !isStreaming && messageEdit == null &&
        messages === saved.messages && messageStartIndex == saved.messageStartIndex &&
        history === saved.history && journal === saved.journal && roleplayMessages == saved.roleplayMessages

internal fun String.isReadOnlyExternalArchiveConversation(): Boolean =
    startsWith(AgentConversationIdentity.EXTERNAL_ARCHIVE_PREFIX)

internal fun agentBooleanForUi(key: String): Boolean = Prefs.isEnabled(key)

internal fun branchSourceUnchanged(a: AgentChatHomeUiState, b: AgentChatHomeUiState): Boolean =
    a.messages == b.messages && a.history == b.history && a.journal == b.journal &&
        a.roleplayMessages == b.roleplayMessages && a.roleplay == b.roleplay

internal fun branchFailureMessageRes(errorMessage: String?): Int = when (errorMessage) {
    "BRANCH_HISTORY_TOO_LARGE" -> R.string.branch_prefix_too_large
    "BRANCH_INTERMEDIATE_REPLY" -> R.string.branch_prefix_intermediate_reply
    "BRANCH_SOURCE_MESSAGE_MISSING" -> R.string.branch_prefix_source_changed
    "BRANCH_UNFINISHED_TOOLS" -> R.string.branch_prefix_unfinished_tools
    else -> R.string.branch_create_failed
}

internal fun branchSuccessMessageRes(initialized: Boolean, historyMode: String): Int = when {
    !initialized -> R.string.branch_setup_required
    historyMode == "journal" -> R.string.branch_created
    else -> R.string.branch_created_reconstructed
}

internal class SessionBranchPorts {
    var onSummariesChanged: () -> Unit = {}
    var onSelectionChanged: (String?) -> Unit = {}
    var onActiveConversationChanged: (String?, AgentChatHomeUiState) -> Unit = { _, _ -> }
    var onModelRefresh: () -> Unit = {}
    var onClearSearch: () -> Unit = {}
    var onResetSearchForBackup: () -> Unit = {}
    var onInvalidateAttachments: () -> Unit = {}
    var onRestoreAttachmentDraft: (String?) -> Unit = {}
    var onSaveAttachmentChanges: (ConversationSubject, AgentChatHomeUiState, AgentChatHomeUiState) -> Unit = { _, _, _ -> }
    var onDeleteAttachmentDraft: suspend (ConversationSubject) -> Unit = {}
    var onResetAttachmentsForBackup: () -> Unit = {}
    var onCancelMessageEdit: () -> Unit = {}
    var onInvalidateAutoTitle: (String) -> Unit = {}
    var onClearAutoTitlesForBackup: () -> Unit = {}
    var onRefreshRuntimeResults: () -> Unit = {}
    var activeRunIdForConversation: (String?) -> String? = { null }
    var onStopRun: (String) -> Unit = {}
    var onAddPendingDelete: (String) -> Unit = {}
    var onRemovePendingDelete: (String) -> Boolean = { false }
    var hasPendingDeletesProvider: () -> Boolean = { false }
    var catalogBoundModelExists: (String?) -> Boolean = { true }
    var fallbackModelDisplayName: () -> String? = { null }
    var withCurrentReasoningCapabilities: (AgentChatHomeUiState) -> AgentChatHomeUiState = { it }
    var availableReasoningEfforts: () -> List<ReasoningEffort> = { emptyList() }
}
