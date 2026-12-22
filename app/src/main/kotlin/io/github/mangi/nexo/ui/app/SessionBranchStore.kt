package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferencePolicy
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import io.github.mangi.nexo.agent.roleplay.CharacterMacros
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.data.model.RoleplayMessageLink
import io.github.mangi.nexo.data.model.RoleplayMessageState
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.application.conversation.ConversationBranchDraft
import io.github.mangi.nexo.application.conversation.ConversationBranchLink
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.fork.conversations.ConversationExtensionSnapshot
import io.github.mangi.nexo.fork.conversations.ConversationFolderException
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.ConversationFolderUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.ui.chat.ChatConversationLoading
import io.github.zhh_lgtm.nexo.ui.chat.ConversationHistoryLoadState
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Narrow StateFlow store owning conversation selection, message-page loading, pin/rename/delete,
 * folders, branch links, branch creation lifecycle, and snapshot persistence coordination.
 */
internal class SessionBranchStore(
    private val scope: CoroutineScope,
    initialConversations: AgentConversationStore.Snapshot,
    val defaultThinkingEnabled: Boolean,
    val snapshotPersister: ConversationSnapshotPersister,
    private val storage: SessionBranchStorage,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainImmediateDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    val conversationLoadMutex = Mutex()
    private val conversationContentPins = mutableMapOf<String, Int>()
    private var conversationBranchJob: Job? = null
    internal val ports = SessionBranchPorts()

    var selectedConversationId: String? = initialConversations.selectedConversationId
        private set
    var conversationsById: PersistentMap<String, AgentChatHomeUiState> =
        initialConversations.conversationsById.toPersistentMap()
        private set
    // Only the active, completely untouched draft can be absent from Room and the sidebar.
    private var unpublishedId: String? = null
    val publishedConversations: PersistentMap<String, AgentChatHomeUiState>
        get() = unpublishedId?.let { conversationsById.removing(it) } ?: conversationsById
    var conversationTitles: Map<String, String> = initialConversations.titles
        private set
    var conversationUpdatedAt: PersistentMap<String, Long> =
        initialConversations.updatedAt.toPersistentMap()
        private set
    var conversationMessageActivity: PersistentMap<String, Long> = persistentHashMapOf()
        private set
    var conversationPinnedIds: Set<String> = initialConversations.pinnedIds
        private set
    var pendingBranchDrafts: Map<String, ConversationBranchDraft> = emptyMap()
        private set
    var conversationExtensions: ConversationExtensionSnapshot = ConversationExtensionSnapshot()
        private set
    var conversationBranches: Map<String, ConversationBranchLink> = emptyMap()
        private set
    var sidebarFolders: List<ConversationFolderUi> = emptyList()
        private set

    var isCreatingConversationBranch by mutableStateOf(false)
        private set
    var canCancelConversationBranch by mutableStateOf(false)
        private set
    var conversationBranchPhase by mutableIntStateOf(R.string.branch_stage_save_source)
        private set
    var homeState by mutableStateOf(
        selectedConversationId?.let(conversationsById::get) ?: emptyChatState(defaultThinkingEnabled),
    )
        private set

    private val conversationLoading = ChatConversationLoading(
        scope = scope,
        contentLock = conversationLoadMutex,
        pages = ConversationMessageWindowHost(
            storage = storage,
            persister = snapshotPersister,
            readConversation = { conversationsById[it] },
            readTitle = { conversationTitles[it].orEmpty() },
            readUpdatedAt = { conversationUpdatedAt[it] ?: 0L },
            isPinned = { it in conversationPinnedIds },
            flushChangesAction = { persistConversations().await() },
            applyWindow = { id, window ->
                val latest = conversationsById[id] ?: return@ConversationMessageWindowHost
                updateConversation(
                    id,
                    latest.copy(
                        messages = window.messages,
                        messageStartIndex = window.messageStartIndex,
                        hasEarlierMessages = window.hasEarlierMessages,
                        roleplayOriginalContents = window.roleplayOriginalContents,
                    ),
                    updateTimestamp = false,
                )
                publishSessionState()
            },
        ),
        onSelectionError = { failure ->
            AndroidAgentLogger.error("Agent conversation load failed: type=${failure.safeLogType()}")
            publishSessionState()
        },
        onPageError = { failure ->
            AndroidAgentLogger.error("Agent message page load failed: type=${failure.safeLogType()}")
            publishSessionState()
        },
    )

    val isLoadingConversation: Boolean get() = conversationLoading.isLoadingConversation
    val conversationLoadFailed: Boolean get() = conversationLoading.conversationLoadFailed
    val historyLoadState: ConversationHistoryLoadState get() = conversationLoading.historyLoadState
    val isLoadingEarlierMessages: Boolean get() = historyLoadState == ConversationHistoryLoadState.Loading

    private val _state = MutableStateFlow(buildUiState())
    val state: StateFlow<SessionBranchUiState> = _state.asStateFlow()

    fun startObservers() {
        val initialIds = publishedConversations.keys
        scope.launch(ioDispatcher) {
            storage.ensureExtensions(initialIds, System.currentTimeMillis()) { conversationUpdatedAt[it] }
            storage.observeExtensions().collectLatest { snapshot ->
                withContext(mainImmediateDispatcher) { applyExtensionsSnapshot(snapshot) }
            }
        }
        scope.launch(ioDispatcher) {
            storage.observeBranchLinks().collectLatest { branches ->
                withContext(mainImmediateDispatcher) { applyBranchLinks(branches) }
            }
        }
    }

    internal fun applyExtensionsSnapshot(snapshot: ConversationExtensionSnapshot) {
        conversationExtensions = snapshot
        sidebarFolders = snapshot.folders.map { ConversationFolderUi(it.id, it.name, it.sortOrder, it.parentId) }
        publishSessionState()
        ports.onSummariesChanged()
    }

    internal fun applyBranchLinks(branches: List<ConversationBranchLink>) {
        conversationBranches = branches.associateBy(ConversationBranchLink::conversationId)
        ports.onSummariesChanged()
    }

    fun ensureConversationExtension(conversationId: String) {
        scope.launch(ioDispatcher) {
            storage.ensureExtensions(
                listOf(conversationId),
                conversationUpdatedAt[conversationId] ?: System.currentTimeMillis(),
            ) { null }
        }
    }

    fun selectConversation(conversationId: String) {
        if (homeState.messageEdit != null) ports.onCancelMessageEdit()
        val state = conversationsById[conversationId] ?: return
        if (conversationId != selectedConversationId) leaveDraft()
        conversationLoading.select(
            alreadyLoaded = state.isConversationLoaded,
            showSelection = {
                ports.onInvalidateAttachments()
                selectedConversationId = conversationId
                updateHomeState(state)
                ports.onRestoreAttachmentDraft(conversationId)
            },
            onSelected = {
                ports.onSelectionChanged(conversationId)
                publishSessionState()
                scope.launch(ioDispatcher) { storage.touchConversation(conversationId) }
            },
            load = { ensureConversationLoaded(conversationId) },
            onReady = {
                ports.onModelRefresh()
                if (homeState.roleplayMessages.pendingRewrites.isNotEmpty()) ports.onRefreshRuntimeResults()
                if (homeState.modelId != null && !ports.catalogBoundModelExists(homeState.modelId)) {
                    ports.fallbackModelDisplayName()?.let { name ->
                        storage.showToastText(storage.unavailableModelNotice(name), long = false)
                    }
                }
                publishSessionState()
                persistConversations()
            },
        )
        publishSessionState()
    }

    fun retryConversationLoad() { selectedConversationId?.let(::selectConversation) }

    suspend fun ensureConversationLoaded(conversationId: String): Boolean =
        withContext(mainImmediateDispatcher) {
            conversationLoadMutex.withLock {
                val state = conversationsById[conversationId] ?: return@withLock false
                if (state.isConversationLoaded) return@withLock true
                snapshotPersister.awaitPending()
                val loaded = storage.loadConversation(conversationId) ?: return@withLock false
                val workflowMode = withContext(ioDispatcher) { storage.loadWorkflowMode(conversationId) }
                val current = conversationsById[conversationId] ?: return@withLock false
                val restored = loaded.copy(
                    input = current.input,
                    pendingImages = current.pendingImages,
                    pendingFileReferences = current.pendingFileReferences,
                    selectedSkillIds = current.selectedSkillIds,
                    workflowMode = workflowMode,
                )
                snapshotPersister.adoptConversation(
                    conversationId, restored, conversationTitles[conversationId].orEmpty(),
                    conversationUpdatedAt[conversationId] ?: 0L, conversationId in conversationPinnedIds,
                )
                val latest = conversationsById[conversationId] ?: return@withLock false
                updateConversation(
                    conversationId,
                    restored.copy(
                        input = latest.input,
                        pendingImages = latest.pendingImages,
                        pendingFileReferences = latest.pendingFileReferences,
                        selectedSkillIds = latest.selectedSkillIds,
                    ),
                    updateTimestamp = false,
                )
                ports.onSummariesChanged()
                true
            }
        }

    suspend fun <T> withLoadedConversations(ids: Set<String>, block: suspend () -> T): T {
        withContext(mainImmediateDispatcher) {
            ids.forEach { conversationContentPins[it] = (conversationContentPins[it] ?: 0) + 1 }
        }
        try {
            ids.forEach { id ->
                val loaded = ensureConversationLoaded(id)
                check(loaded || withContext(mainImmediateDispatcher) { id !in conversationsById }) {
                    "Conversation content unavailable"
                }
            }
            return block()
        } finally {
            withContext(mainImmediateDispatcher + NonCancellable) {
                ids.forEach { id ->
                    val count = (conversationContentPins[id] ?: 1) - 1
                    if (count == 0) conversationContentPins.remove(id) else conversationContentPins[id] = count
                }
                if (ids.isNotEmpty()) persistConversations()
            }
        }
    }

    fun loadEarlierMessages() = requestHistoryPage(ChatConversationLoading.Direction.Earlier)

    fun updateHistoryViewport(atLatest: Boolean) {
        if (!atLatest) {
            conversationLoading.leftLatestViewport()
            publishSessionState()
        } else if (AgentConversationStore.shouldReleaseEarlierMessages(homeState.messages.size)) {
            requestHistoryPage(ChatConversationLoading.Direction.Latest)
        }
    }

    private fun requestHistoryPage(direction: ChatConversationLoading.Direction) {
        val state = homeState
        conversationLoading.requestPage(
            selectedConversationId, direction,
            loaded = state.isConversationLoaded, hasEarlier = state.hasEarlierMessages,
            streaming = state.isStreaming, editing = state.messageEdit != null,
        )
        publishSessionState()
    }

    suspend fun releaseInactiveConversations(saved: Map<String, AgentChatHomeUiState>) {
        conversationLoadMutex.withLock {
            for ((id, state) in saved) {
                if (conversationsById[id]?.isConversationLoaded != true) {
                    snapshotPersister.forgetConversation(id)
                    continue
                }
                if (!state.isConversationLoaded || id == selectedConversationId || id in conversationContentPins ||
                    state.isStreaming || ports.activeRunIdForConversation(id) != null ||
                    state.messageEdit != null || conversationsById[id] !== state
                ) continue
                snapshotPersister.forgetConversation(id)
                if (id == selectedConversationId || id in conversationContentPins ||
                    ports.activeRunIdForConversation(id) != null || conversationsById[id] !== state
                ) continue
                conversationsById = conversationsById.putting(id, AgentConversationStore.unloadConversation(state))
            }
        }
    }

    private fun leaveDraft() {
        val id = unpublishedId ?: return
        if (storage.hasPendingInput(id)) {
            publishDraft(id)
            persistConversations()
        } else {
            unpublishedId = null
            conversationsById = conversationsById.removing(id)
            conversationUpdatedAt = conversationUpdatedAt.removing(id)
            storage.untrackPending(id)
        }
    }

    private fun publishDraft(id: String) {
        if (id != unpublishedId) return
        unpublishedId = null
        conversationUpdatedAt = conversationUpdatedAt.putting(id, System.currentTimeMillis())
        ensureConversationExtension(id)
        ports.onSummariesChanged()
    }

    private fun prepareSelectionChange() {
        conversationLoading.clearSelection()
        if (homeState.messageEdit != null) ports.onCancelMessageEdit()
        leaveDraft()
        ports.onInvalidateAttachments()
    }

    internal fun openEmptyDraft() {
        val id = "draft-${java.util.UUID.randomUUID()}"
        val empty = emptyChatState(defaultThinkingEnabled)
        storage.trackPending(id)
        unpublishedId = id
        conversationsById = conversationsById.putting(id, empty)
        selectedConversationId = id
        updateHomeState(empty)
        ports.onSelectionChanged(id)
        ports.onRestoreAttachmentDraft(id)
        ports.onModelRefresh()
    }

    fun createConversation() {
        prepareSelectionChange()
        openEmptyDraft()
        ports.onClearSearch()
        persistConversations()
    }

    internal suspend fun persistForProject(id: String) {
        check(selectedConversationId == id) { "会话已切换" }
        publishDraft(id)
        check(persistConversations().await()) { "无法保存会话" }
        check(selectedConversationId == id) { "会话已切换" }
    }

    suspend fun createProjectConversation(context: android.content.Context, projectId: String): String {
        val id = withContext(ioDispatcher) {
            io.github.mangi.nexo.fork.projects.ProjectRepository.createBoundConversation(context, projectId, defaultThinkingEnabled)
        }
        updateConversation(id, emptyChatState(defaultThinkingEnabled))
        ports.onClearSearch()
        ports.onSummariesChanged()
        return id
    }

    fun startCharacterConversation(binding: RoleplayBinding, greeting: String) {
        prepareSelectionChange()
        val id = newConversationId()
        val greetingId = "greeting-$id"
        val text = CharacterMacros.expand(
            greeting, CharacterCardCodec.decodeJson(binding.cardSnapshotJson),
            binding.userName, binding.userDescription,
        )
        val transcript = if (text.isBlank()) emptyList() else listOf(
            ConversationMessage(role = "assistant", content = text, messageId = greetingId),
        )
        selectedConversationId = id
        val nextHome = ports.withCurrentReasoningCapabilities(emptyChatState(defaultThinkingEnabled)).copy(
            roleplay = binding, history = transcript, journal = transcript,
            messages = if (text.isBlank()) emptyList() else listOf(AgentMessageUi(greetingId, text, characterEditable = true)),
            roleplayMessages = RoleplayMessageState(
                links = if (text.isBlank()) emptyMap() else mapOf(greetingId to RoleplayMessageLink(greetingId)),
            ),
        )
        updateHomeState(nextHome)
        conversationTitles = conversationTitles + (id to uniqueConversationTitle(binding.characterName, id))
        updateConversation(id, nextHome)
        ports.onModelRefresh()
        ports.onClearSearch()
        ports.onSelectionChanged(id)
        ports.onSummariesChanged()
        persistConversations()
    }

    fun detachCharacter(conversationId: String, characterId: String) {
        val current = conversationsById[conversationId] ?: return
        if (conversationId != selectedConversationId || current.roleplay?.characterId != characterId) return
        val next = RoleplayConversationReducer.detach(current)
        if (next == null || isCreatingConversationBranch || ports.activeRunIdForConversation(conversationId) != null) {
            storage.showToastText("请先结束当前运行或编辑，再取消角色")
            return
        }
        updateConversation(conversationId, next, updateTimestamp = false)
        ports.onSummariesChanged()
        val save = persistConversations()
        scope.launch(mainImmediateDispatcher) {
            if (!save.await()) {
                // Only roll back an untouched snapshot. A new turn may already be using the ordinary assistant.
                if (conversationsById[conversationId] === next) {
                    updateConversation(conversationId, current, updateTimestamp = false)
                    ports.onSummariesChanged()
                }
                storage.showToastText("取消角色未能保存，请重试")
            }
        }
    }

    fun refreshCharacterForRun(
        conversationId: String, runId: String, expected: RoleplayBinding, updated: RoleplayBinding,
    ): Deferred<Boolean>? {
        val current = conversationsById[conversationId] ?: return null
        if (current.roleplay != expected || updated.characterId != expected.characterId ||
            ports.activeRunIdForConversation(conversationId) != runId
        ) return null
        updateConversation(conversationId, current.copy(roleplay = updated))
        return persistConversations()
    }

    fun deleteConversation(conversationId: String) {
        val runId = ports.activeRunIdForConversation(conversationId)
        if (runId != null) {
            ports.onAddPendingDelete(conversationId)
            publishSessionState()
            ports.onStopRun(runId)
            return
        }
        deleteSettledConversation(conversationId)
    }

    fun deleteSettledConversation(conversationId: String) {
        forgetPendingDraft(conversationId)
        pendingBranchDrafts = pendingBranchDrafts - conversationId
        ports.onRemovePendingDelete(conversationId)
        ports.onInvalidateAutoTitle(conversationId)
        storage.requestRemoveBrowserSession(conversationId)
        val wasSelected = selectedConversationId == conversationId
        conversationsById = conversationsById.removing(conversationId)
        conversationTitles = conversationTitles - conversationId
        conversationUpdatedAt = conversationUpdatedAt.removing(conversationId)
        conversationMessageActivity = conversationMessageActivity.removing(conversationId)
        conversationPinnedIds = conversationPinnedIds - conversationId
        if (wasSelected) {
            conversationLoading.clearSelection()
            ports.onInvalidateAttachments()
            val nextId = conversationsById.keys.firstOrNull()
            if (nextId != null) {
                selectedConversationId = nextId
                updateHomeState(conversationsById.getValue(nextId))
                ports.onRestoreAttachmentDraft(nextId)
                selectConversation(nextId)
            } else {
                openEmptyDraft()
            }
        }
        ports.onSelectionChanged(selectedConversationId)
        publishSessionState()
        ports.onSummariesChanged()
        val saved = persistConversations()
        scope.launch(ioDispatcher) {
            try {
                if (saved.await()) {
                    storage.cleanupDeletedConversation(conversationId)
                    ports.onDeleteAttachmentDraft(ConversationSubject.chat(conversationId))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Conversation link cleanup failed: type=${failure.safeLogType()}")
            }
        }
    }

    fun abortPendingConversationDelete(conversationId: String) {
        if (ports.onRemovePendingDelete(conversationId)) {
            publishSessionState()
            storage.showToastRes(R.string.conversation_delete_save_failed, long = true)
        }
    }

    fun renameConversation(conversationId: String, title: String) {
        val trimmed = title.trim()
        if (trimmed.isBlank()) return
        ports.onInvalidateAutoTitle(conversationId)
        publishDraft(conversationId)
        conversationTitles = conversationTitles + (conversationId to trimmed)
        conversationUpdatedAt = conversationUpdatedAt.putting(conversationId, System.currentTimeMillis())
        ports.onSummariesChanged()
        persistConversations()
    }

    fun toggleConversationPin(conversationId: String) {
        setConversationPinned(conversationId, conversationId !in conversationPinnedIds)
    }

    fun setConversationPinned(conversationId: String, pinned: Boolean): Deferred<Boolean>? {
        if (conversationId !in conversationsById || (conversationId in conversationPinnedIds) == pinned) return null
        publishDraft(conversationId)
        conversationPinnedIds = if (pinned) conversationPinnedIds + conversationId else conversationPinnedIds - conversationId
        ports.onSummariesChanged()
        return persistConversations()
    }

    suspend fun createConversationFolder(name: String, parentId: String? = null): String =
        withContext(ioDispatcher) { storage.createFolder(name, parentId) }

    suspend fun renameConversationFolder(folderId: String, name: String) = withContext(ioDispatcher) {
        val folder = conversationExtensions.folders.firstOrNull { it.id == folderId }
            ?: throw ConversationFolderException("NOT_FOUND")
        storage.renameFolder(folder, name)
    }

    suspend fun setConversationFolderPinned(folderId: String, pinned: Boolean) =
        withContext(ioDispatcher) { storage.setFolderPinned(folderId, pinned) }

    suspend fun moveConversationToFolder(conversationId: String, folderId: String?) =
        withContext(ioDispatcher) { storage.moveConversation(conversationId, folderId) }

    suspend fun moveConversationFolder(folderId: String, parentId: String?) =
        withContext(ioDispatcher) { storage.moveFolder(folderId, parentId) }

    suspend fun deleteConversationFolder(folderId: String) =
        withContext(ioDispatcher) { storage.deleteFolder(folderId) }

    fun createConversationBranch(messageId: String) {
        val sourceId = selectedConversationId ?: return
        if (isCreatingConversationBranch) return
        setBranchStatus(creating = true, canCancel = true, phaseRes = R.string.branch_stage_save_source)
        conversationBranchJob = scope.launch {
            try {
                withLoadedConversations(setOf(sourceId)) {
                    conversationLoadMutex.withLock {
                        val source = requireBranchableSource(sourceId)
                        check(persistConversations().await()) { "BRANCH_SAVE_FAILED" }
                        setBranchStatus(true, true, R.string.branch_stage_read_history)
                        val stored = storage.loadBranchSource(sourceId, messageId)
                        val current = requireBranchableSource(sourceId)
                        check(branchSourceUnchanged(source, current))
                        val full = RoleplayConversationReducer.decorate(
                            source.copy(messages = stored.messages, messageStartIndex = 0, hasEarlierMessages = false),
                        )
                        val plan = storage.planBranch(sourceId, full, stored, messageId)
                        check(branchSourceUnchanged(current, requireBranchableSource(sourceId)))
                        val id = plan.draft.node.conversationId
                        if (plan.state.roleplay == null) check(storage.bindNewConversationDefault(id)) { "BRANCH_PROMPT_BINDING_FAILED" }
                        setBranchStatus(true, false, R.string.branch_stage_save_branch)
                        conversationsById = conversationsById.putting(id, plan.state)
                        val sourceTitle = conversationTitles[sourceId]?.takeIf(String::isNotBlank) ?: storage.unnamedTitle()
                        conversationTitles = conversationTitles + (id to uniqueConversationTitle(storage.branchTitleFrom(sourceTitle), id))
                        conversationUpdatedAt = conversationUpdatedAt.putting(id, plan.draft.node.createdAt)
                        pendingBranchDrafts = pendingBranchDrafts + (id to plan.draft)
                        ports.onSummariesChanged()
                        check(persistConversations().await()) { "BRANCH_SAVE_FAILED" }
                        setBranchStatus(true, false, R.string.branch_stage_inherit_settings)
                        val initialized = storage.ensureBranchSetup(id)
                        ports.onSummariesChanged()
                        selectConversation(id)
                        storage.showToastRes(branchSuccessMessageRes(initialized, plan.draft.node.historyMode), long = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.error("Conversation branch failed: type=${failure.safeLogType()}")
                storage.showToastRes(branchFailureMessageRes(failure.message), long = true)
            } finally {
                setBranchStatus(creating = false, canCancel = false, phaseRes = conversationBranchPhase)
                conversationBranchJob = null
            }
        }
    }

    private fun requireBranchableSource(sourceId: String): AgentChatHomeUiState {
        val state = conversationsById[sourceId] ?: error("BRANCH_SOURCE_MISSING")
        check(ports.activeRunIdForConversation(sourceId) == null && !state.isStreaming && !state.isCompacting && state.messageEdit == null)
        return state
    }

    fun cancelConversationBranch() {
        if (canCancelConversationBranch) conversationBranchJob?.cancel()
    }

    fun updateCurrentConversation(state: AgentChatHomeUiState, updateTimestamp: Boolean = true) {
        val conversationId = selectedConversationId
        if (conversationId == null) {
            ports.onSaveAttachmentChanges(ConversationSubject.chat(null), homeState, state)
            updateHomeState(state)
        } else {
            updateConversation(conversationId, state, updateTimestamp = updateTimestamp)
        }
    }

    fun moveCurrentDraftToNewConversation() {
        val draft = homeState
        prepareSelectionChange()
        openEmptyDraft()
        updateCurrentConversation(
            emptyChatState(defaultThinkingEnabled).copy(
                input = draft.input,
                thinkingEnabled = draft.reasoningEffort.enablesReasoning,
                reasoningEffort = draft.reasoningEffort,
                availableReasoningEfforts = ports.availableReasoningEfforts(),
                pendingImages = draft.pendingImages,
                pendingFileReferences = draft.pendingFileReferences,
                modelId = draft.modelId,
                selectedSkillIds = draft.selectedSkillIds,
            ),
        )
        persistConversations()
    }

    fun updateConversation(conversationId: String, state: AgentChatHomeUiState, updateTimestamp: Boolean = true) {
        val before = conversationsById[conversationId]
        val isNewConversation = before == null
        val last = state.messages.lastOrNull()
        val hasNewUserMessage = before != null && before.isConversationLoaded &&
            last is UserMessageUi && last.id != before.messages.lastOrNull()?.id
        if (isNewConversation || hasNewUserMessage || (before?.isStreaming == true && !state.isStreaming)) {
            val now = System.currentTimeMillis()
            conversationMessageActivity = conversationMessageActivity.putting(conversationId, now)
            scope.launch(ioDispatcher) {
                try {
                    storage.recordMessageActivity(conversationId, now)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidAgentLogger.warn("Message activity persistence failed: type=${failure.safeLogType()}")
                }
            }
        }
        ports.onSaveAttachmentChanges(
            ConversationSubject.chat(conversationId),
            before ?: emptyChatState(defaultThinkingEnabled),
            state,
        )
        conversationsById = conversationsById.putting(conversationId, state)
        if (isNewConversation) ensureConversationExtension(conversationId)
        if (updateTimestamp) conversationUpdatedAt = conversationUpdatedAt.putting(conversationId, System.currentTimeMillis())
        if (conversationId == selectedConversationId) updateHomeState(state)
        if (conversationId == unpublishedId && (
                state.messages.isNotEmpty() || state.history.isNotEmpty() || state.input.isNotEmpty() ||
                    state.pendingImages.isNotEmpty() || state.pendingFileReferences.isNotEmpty() ||
                    state.selectedSkillIds.isNotEmpty() || state.modelId != null || state.roleplay != null ||
                    state.workflowMode != before?.workflowMode || state.queuedMessages.isNotEmpty() ||
                    (updateTimestamp && before?.reasoningEffort != state.reasoningEffort)
            )
        ) {
            publishDraft(conversationId)
            persistConversations()
        }
    }

    fun persistConversations(onSaved: (() -> Unit)? = null): Deferred<Boolean> {
        val drafts = pendingBranchDrafts.values.toList()
        val snapshot = AgentConversationStore.Snapshot(
            selectedConversationId?.takeUnless { it == unpublishedId }, publishedConversations, conversationTitles,
            conversationUpdatedAt, conversationPinnedIds, branchDrafts = drafts,
        )
        return snapshotPersister.enqueue(snapshot, onSaved) { loaded ->
            drafts.forEach { draft ->
                if (pendingBranchDrafts[draft.node.conversationId] == draft) {
                    pendingBranchDrafts = pendingBranchDrafts - draft.node.conversationId
                }
            }
            releaseInactiveConversations(loaded)
        }
    }

    suspend fun reloadAfterBackup() {
        val snapshot = withContext(ioDispatcher) { storage.loadBackupSnapshot() }
        withContext(mainImmediateDispatcher) {
            ports.onClearAutoTitlesForBackup()
            pendingBranchDrafts = emptyMap()
            conversationLoading.clearSelection()
            ports.onResetSearchForBackup()
            unpublishedId?.let(storage::untrackPending)
            unpublishedId = null
            selectedConversationId = snapshot.selectedConversationId
            conversationsById = snapshot.conversationsById.toPersistentMap()
            conversationTitles = snapshot.titles
            conversationUpdatedAt = snapshot.updatedAt.toPersistentMap()
            conversationMessageActivity = persistentHashMapOf()
            conversationPinnedIds = snapshot.pinnedIds
            snapshotPersister.replaceRestoreBaseline(snapshot)
            ports.onResetAttachmentsForBackup()
            val selected = selectedConversationId
            if (selected == null) openEmptyDraft() else {
                updateHomeState(conversationsById.getValue(selected))
                ports.onRestoreAttachmentDraft(selected)
                ports.onModelRefresh()
            }
            ports.onSelectionChanged(selectedConversationId)
            ports.onSummariesChanged()
        }
    }

    /** 自动标题重名时补序号；手动重命名仍保持用户输入的原文。 */
    fun uniqueConversationTitle(candidate: String, conversationId: String, maxChars: Int = MAX_TITLE_CHARS): String {
        val base = candidate.trim().ifBlank { storage.unnamedTitle() }
        val existing = conversationTitles.filterKeys { it != conversationId }.values.toSet()
        if (base !in existing) return base
        var index = 2
        while (true) {
            val suffix = " ($index)"
            val stem = base.take((maxChars - suffix.length).coerceAtLeast(1))
                .trimEnd { it.isWhitespace() || it.isHighSurrogate() }
            val next = stem + suffix
            if (next !in existing) return next
            index++
        }
    }

    fun defaultConversationTitle(request: String, references: List<AgentFileReference>): String =
        AgentFileReferencePolicy.titleSource(request, references).lineSequence().firstOrNull().orEmpty().trim().take(MAX_TITLE_CHARS)

    internal fun setSelectedConversationId(id: String?) {
        selectedConversationId = id
        publishSessionState()
    }

    internal fun replaceUnboundHomeState(next: AgentChatHomeUiState) = updateHomeState(next)

    internal fun applyLoadedAttachmentDraft(conversationId: String?, next: AgentChatHomeUiState) {
        if (conversationId == null) {
            if (selectedConversationId == null) updateHomeState(next)
        } else if (conversationId in conversationsById) {
            conversationsById = conversationsById.putting(conversationId, next)
            if (selectedConversationId == conversationId) updateHomeState(next)
        }
    }

    internal fun putConversationTitle(conversationId: String, title: String) { conversationTitles = conversationTitles + (conversationId to title) }
    internal fun removeConversationTitle(conversationId: String) { conversationTitles = conversationTitles - conversationId }
    internal fun putUpdatedAt(conversationId: String, millis: Long) { conversationUpdatedAt = conversationUpdatedAt.putting(conversationId, millis) }

    private fun forgetPendingDraft(id: String) {
        if (unpublishedId == id) unpublishedId = null
        if (id.startsWith("draft-")) storage.untrackPending(id)
    }

    internal fun removeEmptiedConversation(conversationId: String) {
        forgetPendingDraft(conversationId)
        conversationsById = conversationsById.removing(conversationId)
        conversationTitles = conversationTitles - conversationId
        conversationUpdatedAt = conversationUpdatedAt.removing(conversationId)
        conversationMessageActivity = conversationMessageActivity.removing(conversationId)
        if (selectedConversationId == conversationId) {
            ports.onInvalidateAttachments()
            openEmptyDraft()
        }
        ports.onSummariesChanged()
        persistConversations(onSaved = {
            if (!storage.unbindPrompt(conversationId)) AndroidAgentLogger.warn("Conversation prompt binding cleanup failed")
        })
    }

    internal fun publishSessionState() { _state.value = buildUiState() }

    private fun updateHomeState(next: AgentChatHomeUiState) {
        homeState = next
        _state.value = buildUiState()
        ports.onActiveConversationChanged(selectedConversationId, next)
    }

    private fun setBranchStatus(creating: Boolean, canCancel: Boolean, phaseRes: Int) {
        isCreatingConversationBranch = creating
        canCancelConversationBranch = canCancel
        conversationBranchPhase = phaseRes
        publishSessionState()
    }

    private fun buildUiState(): SessionBranchUiState = SessionBranchUiState(
        selectedConversationId = selectedConversationId,
        activeConversation = homeState,
        isLoadingConversation = conversationLoading.isLoadingConversation,
        conversationLoadFailed = conversationLoading.conversationLoadFailed,
        historyLoadState = conversationLoading.historyLoadState,
        isCreatingBranch = isCreatingConversationBranch,
        canCancelBranch = canCancelConversationBranch,
        branchPhaseRes = conversationBranchPhase,
        folders = sidebarFolders,
        hasPendingDeletes = ports.hasPendingDeletesProvider(),
    )
}
