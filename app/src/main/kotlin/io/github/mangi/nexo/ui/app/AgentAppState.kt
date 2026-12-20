package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.roleplay.RoleplayBinding
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.NexoBackupOptions
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.model.ConversationPaneUiState
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.ui.chat.ChatAttachmentIntake
import io.github.zhh_lgtm.nexo.ui.chat.ConversationHistoryLoadState
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred

/**
 * Thin facade coordinating the 5 narrow StateFlow stores (`SessionBranchStore`,
 * `ConversationStreamStore`, `ComposerDraftStore`, `ModelToolSelectionStore`,
 * `ConversationSearchArchiveStore`) plus the two run collaborators.
 *
 * Preserves 100% caller API compatibility (Compose snapshot properties + all 68+ actions) while
 * exposing lifecycle-aware `StateFlow` stores directly for new consumers.
 */
internal class AgentAppState(
    context: Context,
    private val scope: CoroutineScope,
    initialConversations: AgentConversationStore.Snapshot,
    private val prepareRuntimeConfig: suspend (String?) -> ModelConfig? = RuntimeConfigRepository::runtimeConfigForSelection,
) {
    internal data class ChatTitleInput(
        val expected: String,
        val prompt: String,
        val config: ModelConfig?,
        val onDeviceOnly: Boolean,
    )

    private val appContext = context.applicationContext
    private val defaultThinkingEnabled = agentBooleanForUi(Prefs.Keys.AGENT_THINKING_ENABLED)
    private val summaryProjector = ConversationSummaryProjector(appContext)
    private val attachmentIntake = ChatAttachmentIntake()

    val sessionBranchStore: SessionBranchStore = SessionBranchStore(
        scope = scope,
        initialConversations = initialConversations,
        defaultThinkingEnabled = defaultThinkingEnabled,
        snapshotPersister = AndroidConversationSnapshotPersister(
            ConversationSaveQueue(appContext, scope, initialConversations),
        ),
        storage = AndroidSessionBranchStorage(appContext),
    )

    val modelSelectionStore: ModelToolSelectionStore = ModelToolSelectionStore.create(
        appContext = appContext,
        scope = scope,
        defaultThinkingEnabled = defaultThinkingEnabled,
        readHomeState = { sessionBranchStore.homeState },
        readSelectedConversationId = { sessionBranchStore.selectedConversationId },
        updateCurrentConversation = sessionBranchStore::updateCurrentConversation,
        updateConversation = sessionBranchStore::updateConversation,
        replaceUnboundHomeState = sessionBranchStore::replaceUnboundHomeState,
        persistConversations = { sessionBranchStore.persistConversations() },
    )

    val streamStore: ConversationStreamStore = ConversationStreamStore(
        scope = scope,
        defaultThinkingEnabled = defaultThinkingEnabled,
        gateway = AndroidStreamRuntimeGateway(appContext),
        readSelectedConversationId = { sessionBranchStore.selectedConversationId },
        readHomeState = { sessionBranchStore.homeState },
        readConversationsById = { sessionBranchStore.conversationsById },
        readConversationTitle = { id -> sessionBranchStore.conversationTitles[id] },
        isModelPickerChanging = { modelSelectionStore.modelPickerState.isChanging },
        updateCurrentConversation = sessionBranchStore::updateCurrentConversation,
        updateConversation = sessionBranchStore::updateConversation,
        putConversationTitle = sessionBranchStore::putConversationTitle,
        uniqueConversationTitle = sessionBranchStore::uniqueConversationTitle,
        persistConversations = sessionBranchStore::persistConversations,
    )

    // Preserved reflection seam for AgentAppStateConversationLoadingTest (`getDeclaredField("runStore")`).
    private val runStore: AgentRunStore = streamStore.runStore

    val searchArchiveStore: ConversationSearchArchiveStore = ConversationSearchArchiveStore(
        scope = scope,
        initialSelectedConversationId = initialConversations.selectedConversationId,
        defaultThinkingEnabled = defaultThinkingEnabled,
        gateway = AndroidSearchArchiveGateway(appContext),
        projectSummaries = { noticeText ->
            summaryProjector.project(
                conversationsById = sessionBranchStore.publishedConversations,
                conversationTitles = sessionBranchStore.conversationTitles,
                conversationUpdatedAt = sessionBranchStore.conversationUpdatedAt,
                conversationPinnedIds = sessionBranchStore.conversationPinnedIds,
                conversationMessageActivity = sessionBranchStore.conversationMessageActivity,
                conversationExtensions = sessionBranchStore.conversationExtensions,
                conversationBranches = sessionBranchStore.conversationBranches,
                runStore = streamStore.runStore,
                noticeText = noticeText,
            )
        },
        readConversationsById = { sessionBranchStore.conversationsById },
        readSelectedConversationId = { sessionBranchStore.selectedConversationId },
        readConversationTitles = { sessionBranchStore.conversationTitles },
        readSidebarFolders = { sessionBranchStore.sidebarFolders },
        readLoadMutex = { sessionBranchStore.conversationLoadMutex },
        readPersister = { sessionBranchStore.snapshotPersister },
        selectConversation = sessionBranchStore::selectConversation,
        withLoadedConversations = { ids, block -> sessionBranchStore.withLoadedConversations(ids, block) },
        updateConversation = sessionBranchStore::updateConversation,
        putConversationTitle = sessionBranchStore::putConversationTitle,
        putUpdatedAt = sessionBranchStore::putUpdatedAt,
        persistConversations = { sessionBranchStore.persistConversations() },
        reloadAfterBackup = sessionBranchStore::reloadAfterBackup,
        isLocallyBusy = streamStore::hasActiveOrStreamingRuns,
        activeRunIdForConversation = streamStore.runStore::activeRunId,
        registerReplayRun = { runId, conversationId -> streamStore.runStore.register(runId, conversationId, observed = false) },
        applyRunEvent = { runId, event -> streamStore.applyRunEvent(runId, event) },
        applyRunResult = { runId, result -> streamStore.applyRunResult(runId, result) },
    )

    val composerStore: ComposerDraftStore = ComposerDraftStore(
        scope = scope,
        attachmentIntake = attachmentIntake,
        readSelectedConversationId = { sessionBranchStore.selectedConversationId },
        readHomeState = { sessionBranchStore.homeState },
        readConversation = { id -> sessionBranchStore.conversationsById[id] },
        readConversationTitle = { id -> sessionBranchStore.conversationTitles[id] },
        isPendingDelete = { id -> id != null && id in streamStore.pendingConversationDeletes },
        isPendingGoalEdit = { id -> id != null && id in streamStore.pendingGoalEdits },
        activeRunIdForConversation = streamStore.runStore::activeRunId,
        isRunStopRequested = streamStore.runStore::isStopRequested,
        conversationIdForRun = streamStore::conversationIdForRun,
        ownedAutoTitleFallback = streamStore::ownedAutoTitleFallback,
        cancelAutoTitleJob = streamStore::cancelAutoTitleJob,
        recordAutoTitleFallback = streamStore::recordAutoTitleFallback,
        invalidateAutoTitle = streamStore::invalidateAutoTitle,
        uniqueConversationTitle = { candidate, id -> sessionBranchStore.uniqueConversationTitle(candidate, id) },
        defaultConversationTitle = sessionBranchStore::defaultConversationTitle,
        setSelectedConversationId = sessionBranchStore::setSelectedConversationId,
        putConversationTitle = sessionBranchStore::putConversationTitle,
        removeConversationTitle = sessionBranchStore::removeConversationTitle,
        updateCurrentConversation = sessionBranchStore::updateCurrentConversation,
        updateConversation = sessionBranchStore::updateConversation,
        applyLoadedAttachmentDraft = sessionBranchStore::applyLoadedAttachmentDraft,
        moveCurrentDraftToNewConversation = sessionBranchStore::moveCurrentDraftToNewConversation,
        createConversation = sessionBranchStore::createConversation,
        cancelMessageEdit = streamStore::cancelMessageEdit,
        setPaneSelectedConversationId = searchArchiveStore::setSelectedConversationId,
        refreshConversationSummaries = searchArchiveStore::refreshConversationSummaries,
        persistConversations = { sessionBranchStore.persistConversations() },
        launchRun = { req ->
            runLauncher.launchConversationRun(
                RunLaunchParams(
                    conversationId = req.conversationId,
                    runId = req.runId,
                    prompt = req.prompt,
                    images = req.images,
                    history = req.history,
                    userHistoryMessage = req.userHistoryMessage,
                    messages = req.messages,
                    state = req.state,
                    reasoningEffort = req.reasoningEffort,
                    selectedSkillIds = req.selectedSkillIds,
                    promptOptimizationSource = req.promptOptimizationSource,
                    previousOptimizedPrompt = req.previousOptimizedPrompt,
                    promptOptimizationFileReferences = req.promptOptimizationFileReferences,
                    sourcePluginIds = req.sourcePluginIds,
                    sourcePluginRequestIds = req.sourcePluginRequestIds,
                ),
            )
        },
    ).also { store ->
        store.gateway = AndroidComposerDraftGateway(
            appContext = appContext,
            scope = scope,
            attachmentIntake = attachmentIntake,
            currentSubject = { ConversationSubject.chat(sessionBranchStore.selectedConversationId) },
            readHomeState = { sessionBranchStore.homeState },
            updateCurrentConversation = sessionBranchStore::updateCurrentConversation,
            ensureAttachmentDraftLoaded = store::ensureAttachmentDraftLoaded,
        )
    }

    private val runLauncher: ConversationRunLauncher = ConversationRunLauncher(
        appContext = appContext,
        scope = scope,
        prepareRuntimeConfig = prepareRuntimeConfig,
        sessionStore = sessionBranchStore,
        streamStore = streamStore,
        modelStore = modelSelectionStore,
        composerStore = composerStore,
        searchArchiveStore = searchArchiveStore,
    )

    private val runRecoveryCoordinator: ConversationRunRecoveryCoordinator = ConversationRunRecoveryCoordinator(
        appContext = appContext,
        scope = scope,
        sessionStore = sessionBranchStore,
        streamStore = streamStore,
        searchArchiveStore = searchArchiveStore,
        runLauncher = runLauncher,
        verdictFor = NexoToolDescriptors::replayVerdict,
    )

    init {
        wireCollaborators()
        if (sessionBranchStore.selectedConversationId == null) sessionBranchStore.openEmptyDraft()
        else composerStore.restoreAttachmentDraft()
        searchArchiveStore.refreshConversationSummaries()
        sessionBranchStore.startObservers()
        modelSelectionStore.startObservingCatalog()
        runRecoveryCoordinator.startInitialRecovery()
    }

    private fun wireCollaborators() {
        sessionBranchStore.ports.apply {
            onSummariesChanged = searchArchiveStore::refreshConversationSummaries
            onSelectionChanged = searchArchiveStore::setSelectedConversationId
            onActiveConversationChanged = { id, active ->
                modelSelectionStore.syncFromActiveConversation(active)
                composerStore.syncFromActiveConversation(id, active)
            }
            onModelRefresh = modelSelectionStore::refreshConversationModel
            onClearSearch = { searchArchiveStore.updateSearchQuery("") }
            onResetSearchForBackup = { searchArchiveStore.resetForBackup(sessionBranchStore.selectedConversationId) }
            onInvalidateAttachments = composerStore::invalidateAttachments
            onRestoreAttachmentDraft = composerStore::restoreAttachmentDraft
            onSaveAttachmentChanges = composerStore::saveAttachmentChanges
            onDeleteAttachmentDraft = composerStore::deleteAttachmentDraft
            onResetAttachmentsForBackup = composerStore::resetAttachmentsForBackup
            onCancelMessageEdit = streamStore::cancelMessageEdit
            onInvalidateAutoTitle = streamStore::invalidateAutoTitle
            onClearAutoTitlesForBackup = streamStore::clearAutoTitles
            onRefreshRuntimeResults = runRecoveryCoordinator::refreshRuntimeResults
            activeRunIdForConversation = streamStore.runStore::activeRunId
            onStopRun = streamStore::stopRun
            onAddPendingDelete = streamStore::addPendingDelete
            onRemovePendingDelete = streamStore::removePendingDelete
            hasPendingDeletesProvider = streamStore::hasPendingDeletes
            catalogBoundModelExists = { id -> modelSelectionStore.catalogBoundModel(id) != null }
            fallbackModelDisplayName = { modelSelectionStore.modelPickerState.selectedModel?.displayName }
            withCurrentReasoningCapabilities = modelSelectionStore::withCurrentReasoningCapabilities
            availableReasoningEfforts = modelSelectionStore::availableReasoningEfforts
        }

        streamStore.onLaunchRun = runLauncher::launchConversationRun
        streamStore.onConfirmOptimizedPrompt = runLauncher::confirmOptimizedChatPrompt
        streamStore.onSettleSupplementReceipt = composerStore::settleSupplementReceipt
        streamStore.onFinishSubmissionDelivery = composerStore::finishSubmissionDelivery
        streamStore.onDispatchQueuedMessage = composerStore::dispatchQueuedMessage
        streamStore.onDeleteSettledConversation = sessionBranchStore::deleteSettledConversation
        streamStore.onAbortPendingConversationDelete = sessionBranchStore::abortPendingConversationDelete
        streamStore.onRemoveEmptiedConversation = sessionBranchStore::removeEmptiedConversation
        streamStore.onSummariesChanged = searchArchiveStore::refreshConversationSummaries
        streamStore.onPendingDeletesChanged = sessionBranchStore::publishSessionState

        modelSelectionStore.syncFromActiveConversation(sessionBranchStore.homeState)
        composerStore.syncFromActiveConversation(sessionBranchStore.selectedConversationId, sessionBranchStore.homeState)
    }

    // --- Delegated Compose snapshot properties (exact caller compatibility) ---
    val isLoadingConversation: Boolean get() = sessionBranchStore.isLoadingConversation
    val conversationLoadFailed: Boolean get() = sessionBranchStore.conversationLoadFailed
    val historyLoadState: ConversationHistoryLoadState get() = sessionBranchStore.historyLoadState
    val isLoadingEarlierMessages: Boolean get() = sessionBranchStore.isLoadingEarlierMessages
    val isCreatingConversationBranch: Boolean get() = sessionBranchStore.isCreatingConversationBranch
    val canCancelConversationBranch: Boolean get() = sessionBranchStore.canCancelConversationBranch
    val conversationBranchPhase: Int get() = sessionBranchStore.conversationBranchPhase
    val homeState: AgentChatHomeUiState get() = sessionBranchStore.homeState
    val modelPickerState: AgentModelPickerUiState get() = modelSelectionStore.modelPickerState
    val conversationPaneState: ConversationPaneUiState get() = searchArchiveStore.conversationPaneState

    // --- Runtime recovery & backup ---
    fun refreshRuntimeResults() = runRecoveryCoordinator.refreshRuntimeResults()

    suspend fun exportBackup(
        output: OutputStream,
        password: String? = null,
        onProgress: (NexoBackupProgress) -> Unit = {},
        options: NexoBackupOptions = NexoBackupOptions(),
    ): NexoBackupSummary = searchArchiveStore.exportBackup(output, password, onProgress, options)

    suspend fun importBackup(
        input: InputStream,
        password: String? = null,
        onPhase: (String) -> Unit = {},
    ): NexoBackupSummary = searchArchiveStore.importBackup(input, password, onPhase)

    suspend fun importEtaBackup(input: InputStream, password: String? = null, onPhase: (String) -> Unit = {}): NexoBackupSummary =
        searchArchiveStore.importEtaBackup(input, password, onPhase)
    suspend fun openAssistantConversation(conversationKey: String): Boolean =
        searchArchiveStore.openAssistantConversation(conversationKey)

    suspend fun openArchivedConversation(source: String, conversationKey: String): Boolean =
        searchArchiveStore.openArchivedConversation(source, conversationKey)

    // --- Model, reasoning, workflow, and skill selection ---
    fun updateThinkingEnabled(enabled: Boolean) = modelSelectionStore.updateThinkingEnabled(enabled)
    fun updateReasoningEffort(effort: ReasoningEffort) = modelSelectionStore.updateReasoningEffort(effort)
    fun continueWorkflow(command: io.github.mangi.nexo.agent.runtime.WorkflowCommand) = runLauncher.continueWorkflow(command)
    suspend fun saveWorkflowGoal(conversationId: String, edit: OwnerGoalEdit) = streamStore.saveWorkflowGoal(conversationId, edit)
    fun updateWorkflowMode(mode: WorkflowMode) = modelSelectionStore.updateWorkflowMode(mode)
    fun updateSelectedSkillIds(skillIds: List<String>) = modelSelectionStore.updateSelectedSkillIds(skillIds)
    fun selectModel(modelId: String) = modelSelectionStore.selectModel(modelId)

    // --- Search, archive, export, and folders ---
    fun updateSearchQuery(query: String) = searchArchiveStore.updateSearchQuery(query)
    fun setConversationArchiveViewOpen(open: Boolean) = searchArchiveStore.setConversationArchiveViewOpen(open)
    suspend fun createConversationFolder(name: String, parentId: String? = null): String =
        sessionBranchStore.createConversationFolder(name, parentId)
    suspend fun renameConversationFolder(folderId: String, name: String) =
        sessionBranchStore.renameConversationFolder(folderId, name)
    suspend fun setConversationFolderPinned(folderId: String, pinned: Boolean) =
        sessionBranchStore.setConversationFolderPinned(folderId, pinned)
    suspend fun moveConversationToFolder(conversationId: String, folderId: String?) =
        sessionBranchStore.moveConversationToFolder(conversationId, folderId)
    suspend fun moveConversationFolder(folderId: String, parentId: String?) =
        sessionBranchStore.moveConversationFolder(folderId, parentId)
    suspend fun deleteConversationFolder(folderId: String) = sessionBranchStore.deleteConversationFolder(folderId)
    fun archiveConversation(conversationId: String) = searchArchiveStore.archiveConversation(conversationId)
    fun restoreConversation(conversationId: String) = searchArchiveStore.restoreConversation(conversationId)
    suspend fun exportConversationMarkdown(conversationId: String): String? =
        searchArchiveStore.exportConversationMarkdown(conversationId)

    // --- Conversation selection, pagination, CRUD, and branching ---
    fun selectConversation(conversationId: String) = sessionBranchStore.selectConversation(conversationId)
    fun retryConversationLoad() = sessionBranchStore.retryConversationLoad()
    fun loadEarlierMessages() = sessionBranchStore.loadEarlierMessages()
    fun updateHistoryViewport(atLatest: Boolean) = sessionBranchStore.updateHistoryViewport(atLatest)
    fun createConversation() = sessionBranchStore.createConversation()

    suspend fun createProjectConversation(context: android.content.Context, projectId: String) =
        sessionBranchStore.createProjectConversation(context, projectId)
    fun startCharacterConversation(binding: RoleplayBinding, greeting: String) =
        sessionBranchStore.startCharacterConversation(binding, greeting)

    fun detachCharacter(conversationId: String, characterId: String) =
        sessionBranchStore.detachCharacter(conversationId, characterId)
    fun selectReplyCandidate(messageId: String, index: Int) = streamStore.selectReplyCandidate(messageId, index)
    fun deleteConversation(conversationId: String) = sessionBranchStore.deleteConversation(conversationId)
    fun renameConversation(conversationId: String, title: String) = sessionBranchStore.renameConversation(conversationId, title)
    fun toggleConversationPin(conversationId: String) = sessionBranchStore.toggleConversationPin(conversationId)
    fun setConversationPinned(conversationId: String, pinned: Boolean): Deferred<Boolean>? =
        sessionBranchStore.setConversationPinned(conversationId, pinned)
    fun createConversationBranch(messageId: String) = sessionBranchStore.createConversationBranch(messageId)
    fun isConversationBusy(id: String): Boolean = streamStore.isConversationBusy(id)
    fun cancelConversationBranch() = sessionBranchStore.cancelConversationBranch()

    // --- Composer, drafts, attachments, queue, direct media, and recovered input ---
    fun sendCurrentMessage(submittedText: String? = null): Boolean = composerStore.sendCurrentMessage(submittedText)
    fun interruptAndSendCurrentMessage(submittedText: String? = null): Boolean =
        composerStore.interruptAndSendCurrentMessage(submittedText)
    fun submitComposerMessage(text: String, interrupt: Boolean, onSettled: (Boolean) -> Unit) =
        composerStore.submitComposerMessage(text, interrupt, onSettled)
    fun sendDirectMedia(submittedText: String, action: RuntimeDirectMediaActions.Action): Boolean =
        runLauncher.sendDirectMedia(submittedText, action)
    suspend fun resumeRecoveredRunInput(
        request: RunInputRequest,
        answer: String,
        retryPendingDispatch: Boolean = false,
    ): Boolean = runRecoveryCoordinator.resumeRecoveredRunInput(request, answer, retryPendingDispatch)
    fun consumeInputSync(conversationId: String?, version: Int, text: String) =
        composerStore.consumeInputSync(conversationId, version, text)
    suspend fun insertPluginDraft(
        expectedConversation: String?,
        text: String,
        sourcePluginId: String? = null,
        sourcePluginRequestId: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = composerStore.insertPluginDraft(
        expectedConversation, text, sourcePluginId, sourcePluginRequestId, stillCurrent,
    )
    suspend fun pluginDraft(expectedConversation: String?): String? = composerStore.pluginDraft(expectedConversation)
    fun steerQueuedMessage(id: String) = composerStore.steerQueuedMessage(id)
    fun recallQueuedMessage(id: String, currentDraftText: String) = composerStore.recallQueuedMessage(id, currentDraftText)
    fun removeQueuedMessage(id: String) = composerStore.removeQueuedMessage(id)
    fun attachImage(uri: String) = composerStore.attachImage(uri)
    fun removePendingImage(id: String) = composerStore.removePendingImage(id)
    fun attachFiles(uris: List<String>) = composerStore.attachFiles(uris)
    fun attachFolder(uri: String) = composerStore.attachFolder(uri)
    fun attachFilePath(path: String) = composerStore.attachFilePath(path)
    fun removePendingFileReference(id: String) = composerStore.removePendingFileReference(id)
    fun acceptSharedContent(request: IncomingShareRequest) = composerStore.acceptSharedContent(request)

    // --- Message editing, turn revision, context compaction, and run cancellation ---
    fun beginMessageEdit(messageId: String) = streamStore.beginMessageEdit(messageId)
    fun cancelMessageEdit() = streamStore.cancelMessageEdit()
    fun messageRevisionImpact(messageId: String): MessageRevisionImpact? = streamStore.messageRevisionImpact(messageId)
    fun deleteMessageTurn(messageId: String) = streamStore.deleteMessageTurn(messageId)
    fun regenerateMessage(messageId: String) = streamStore.regenerateMessage(messageId)
    suspend fun retryFailedMessage(messageId: String) = streamStore.retryFailedMessage(messageId)
    fun compactCurrentContext(selection: IntRange? = null, selections: List<IntRange> = emptyList()) =
        streamStore.compactCurrentContext(selection, selections)
    fun stopCurrentRun() = streamStore.stopCurrentRun()
    fun currentRunPhase() = streamStore.currentRunPhase()
    fun isCurrentRunPaused() = currentRunPhase() == io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunPhase.Paused
    fun setCurrentRunPaused(paused: Boolean) = streamStore.setCurrentRunPaused(paused)

    // --- Preserved reflection seams for AgentAppStateConversationLoadingTest ---
    private fun setConversationStreaming(runId: String, isStreaming: Boolean) =
        streamStore.setConversationStreaming(runId, isStreaming)

    private fun applyRunResult(
        runId: String,
        result: AgentRuntimeWire.RunResult,
        acknowledgeRuntimeResult: Boolean = false,
        autoTitle: ChatTitleInput? = null,
    ) = streamStore.applyRunResult(runId, result, acknowledgeRuntimeResult, autoTitle)
}

internal data class MessageRevisionImpact(
    val laterTurnCount: Int,
)
