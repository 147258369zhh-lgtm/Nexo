package io.github.mangi.nexo.ui.app

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
import io.github.mangi.nexo.agent.accessibility.textResource
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.application.prompt.PreparedPromptPreset
import io.github.mangi.nexo.application.prompt.promptPresetAccess
import io.github.mangi.nexo.data.repository.DraftPreset
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.nexo.agent.runtime.AgentRunArchiveStore
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ConversationDraft
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.EtaBackupMigration
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.data.repository.requireIdle
import io.github.mangi.nexo.data.repository.export
import io.github.mangi.nexo.data.repository.NexoBackupOptions
import io.github.mangi.nexo.data.repository.NexoBackupProgress
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.data.repository.NexoFullBackupArchive
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.conversations.MANUAL_ARCHIVE_REASON
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.MessageEditUiState
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.UserMessageUi
import java.util.UUID
import io.github.zhh_lgtm.nexo.ui.chat.ChatAttachmentIntake
import io.github.zhh_lgtm.nexo.run.ChatSubmissionDelivery
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class ComposerLaunchRequest(
    val conversationId: String,
    val runId: String,
    val prompt: String,
    val images: List<PendingImageUi>,
    val history: List<ConversationMessage>,
    val userHistoryMessage: ConversationMessage?,
    val messages: List<AgentChatMessageUi>,
    val state: AgentChatHomeUiState,
    val reasoningEffort: ReasoningEffort,
    val selectedSkillIds: List<String>,
    val promptOptimizationSource: String,
    val previousOptimizedPrompt: String?,
    val promptOptimizationFileReferences: List<AgentFileReference>,
    val sourcePluginIds: Set<String>,
    val sourcePluginRequestIds: Set<String>,
)

internal data class RunLaunchParams(
    val conversationId: String,
    val runId: String,
    val prompt: String,
    val images: List<PendingImageUi>,
    val history: List<ConversationMessage>,
    val userHistoryMessage: ConversationMessage?,
    val messages: List<AgentChatMessageUi>,
    val state: AgentChatHomeUiState,
    val reasoningEffort: ReasoningEffort,
    val operation: String = AgentRuntimeWire.OP_CHAT,
    val rewriteTargetMessageId: String? = null,
    val compactionSelection: IntRange? = null,
    val compactionSelections: List<IntRange> = emptyList(),
    val selectedSkillIds: List<String> = state.selectedSkillIds,
    val directMediaRequest: AgentRuntimeWire.RunRequest? = null,
    val promptOptimizationSource: String? = null,
    val previousOptimizedPrompt: String? = null,
    val promptOptimizationFileReferences: List<AgentFileReference> = emptyList(),
    val inheritedOnDeviceOnly: Boolean = false,
    val workflowCommand: io.github.mangi.nexo.agent.runtime.WorkflowCommand? = null,
    val sourcePluginIds: Set<String> = emptySet(),
    val sourcePluginRequestIds: Set<String> = emptySet(),
)

internal interface ComposerDraftGateway {
    fun activeDraft(subject: ConversationSubject): ConversationDraft?
    fun cachedDraft(subject: ConversationSubject, prompt: String): ConversationDraft?
    suspend fun insertExternalDraft(
        subject: ConversationSubject,
        text: String,
        sourcePluginId: String?,
        sourcePluginRequestId: String?,
        stillCurrent: () -> Boolean,
    ): Boolean
    suspend fun loadPluginDraft(subject: ConversationSubject): ConversationDraft?
    fun saveRecalledDraft(subject: ConversationSubject, draft: ConversationDraft): Deferred<Unit>
    fun saveRecalledAttachments(subject: ConversationSubject, attachments: ConversationAttachments): Deferred<Unit>
    fun isTerminalToolsEnabled(): Boolean
    fun bindNewConversationDefault(conversationId: String): Boolean
    fun promptBinding(conversationId: String): io.github.mangi.nexo.agent.prompt.PromptScopeBinding?
    suspend fun preparePreset(preset: DraftPreset, text: String): PreparedPromptPreset
    fun bindPreset(template: PromptTemplate, conversationId: String): PromptTemplateStore.SubmissionBinding?
    fun rollbackPreset(binding: PromptTemplateStore.SubmissionBinding): Boolean
    fun unbindPrompt(conversationId: String): Boolean
    suspend fun sendSupplement(
        runId: String,
        content: String,
        queueId: String,
        sourcePluginIds: Set<String>,
        sourcePluginRequestIds: Set<String>,
    ): ChatSubmissionDelivery.Outcome
    fun showToastRes(resId: Int, long: Boolean = false)
    fun showToastText(text: String, long: Boolean = true)
    fun resetLoadedAttachmentDrafts()
    fun markAttachmentDraftLoaded(subject: ConversationSubject)
    fun forgetAttachmentDraftLoaded(subject: ConversationSubject)
    fun clearAttachmentDraft(subject: ConversationSubject)
    fun saveAttachmentDraftChanges(subject: ConversationSubject, before: AgentChatHomeUiState, after: AgentChatHomeUiState)
    suspend fun deleteAttachmentDraft(subject: ConversationSubject)
    suspend fun restoreAttachmentDraft(
        subject: ConversationSubject,
        readCurrent: () -> AgentChatHomeUiState?,
        apply: (AgentChatHomeUiState) -> Unit,
    )
    fun attachImage(uri: String)
    fun removePendingImage(id: String)
    fun attachFiles(uris: List<String>)
    fun attachFolder(uri: String)
    fun attachFilePath(path: String)
    fun removePendingFileReference(id: String)
    fun attachSharedUris(request: IncomingShareRequest)
}

internal class AndroidComposerDraftGateway(
    private val appContext: Context,
    scope: CoroutineScope,
    attachmentIntake: ChatAttachmentIntake,
    currentSubject: () -> ConversationSubject,
    readHomeState: () -> AgentChatHomeUiState,
    updateCurrentConversation: (AgentChatHomeUiState, Boolean) -> Unit,
    ensureAttachmentDraftLoaded: suspend (ConversationSubject) -> Unit,
) : ComposerDraftGateway {
    private val attachmentDraftCoordinator = ChatAttachmentDraftCoordinator(appContext, scope) { resource ->
        NexoNotice.show(appContext, resource, NexoNotice.LONG)
    }

    private val attachmentActions = ChatAttachmentActions(
        appContext = appContext,
        scope = scope,
        attachmentIntake = attachmentIntake,
        currentSubject = currentSubject,
        ensureAttachmentDraftLoaded = ensureAttachmentDraftLoaded,
        isDraftLoaded = attachmentDraftCoordinator::isLoaded,
        readState = readHomeState,
        writeState = updateCurrentConversation,
    )

    override fun activeDraft(subject: ConversationSubject): ConversationDraft? =
        ConversationDraftRepository.get(appContext).activeDraft(subject)

    override fun cachedDraft(subject: ConversationSubject, prompt: String): ConversationDraft? =
        ConversationDraftRepository.get(appContext).cachedDraft(subject, prompt)

    override suspend fun insertExternalDraft(
        subject: ConversationSubject,
        text: String,
        sourcePluginId: String?,
        sourcePluginRequestId: String?,
        stillCurrent: () -> Boolean,
    ): Boolean = ConversationDraftRepository.get(appContext).insertExternal(
        subject, text, sourcePluginId, sourcePluginRequestId, stillCurrent,
    )

    override suspend fun loadPluginDraft(subject: ConversationSubject): ConversationDraft? {
        val repository = ConversationDraftRepository.get(appContext)
        return repository.activeDraft(subject) ?: repository.load(repository.open(subject))
    }

    override fun saveRecalledDraft(subject: ConversationSubject, draft: ConversationDraft): Deferred<Unit> {
        val repository = ConversationDraftRepository.get(appContext)
        return repository.save(repository.open(subject), draft)
    }

    override fun saveRecalledAttachments(
        subject: ConversationSubject,
        attachments: ConversationAttachments,
    ): Deferred<Unit> {
        val repository = ConversationAttachmentDrafts.get(appContext)
        return repository.save(repository.open(subject), attachments)
    }

    override fun isTerminalToolsEnabled(): Boolean = agentBooleanForUi(Prefs.Keys.AGENT_TERMINAL_TOOLS)

    override fun bindNewConversationDefault(conversationId: String): Boolean =
        PromptInjectionStore.bindNewConversationDefault(conversationId)

    override fun promptBinding(conversationId: String) =
        PromptInjectionStore.binding(PromptTarget.conversation(conversationId))

    override suspend fun preparePreset(preset: DraftPreset, text: String) = promptPresetAccess.prepare(appContext, preset, text)

    override fun bindPreset(template: PromptTemplate, conversationId: String) =
        PromptInjectionStore.bindForSubmission(template, conversationId)

    override fun rollbackPreset(binding: PromptTemplateStore.SubmissionBinding) =
        PromptInjectionStore.rollbackSubmission(binding)

    override fun unbindPrompt(conversationId: String): Boolean =
        PromptInjectionStore.unbind(PromptTarget.conversation(conversationId))

    override suspend fun sendSupplement(
        runId: String,
        content: String,
        queueId: String,
        sourcePluginIds: Set<String>,
        sourcePluginRequestIds: Set<String>,
    ): ChatSubmissionDelivery.Outcome {
        val outcome = withContext(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).supplement(
                runId, content, queueId, sourcePluginIds, sourcePluginRequestIds,
            )
        }
        return when (outcome) {
            AgentRuntimeClient.SupplementOutcome.ACCEPTED -> ChatSubmissionDelivery.Outcome.ACCEPTED
            AgentRuntimeClient.SupplementOutcome.NOT_ACCEPTING -> ChatSubmissionDelivery.Outcome.NOT_ACCEPTING
            AgentRuntimeClient.SupplementOutcome.UNAVAILABLE -> ChatSubmissionDelivery.Outcome.UNAVAILABLE
        }
    }

    override fun showToastRes(resId: Int, long: Boolean) {
        NexoNotice.show(appContext, resId, if (long) NexoNotice.LONG else NexoNotice.SHORT)
    }

    override fun showToastText(text: String, long: Boolean) {
        NexoNotice.show(appContext, text, if (long) NexoNotice.LONG else NexoNotice.SHORT)
    }

    override fun resetLoadedAttachmentDrafts() = attachmentDraftCoordinator.resetLoaded()
    override fun markAttachmentDraftLoaded(subject: ConversationSubject) = attachmentDraftCoordinator.markLoaded(subject)
    override fun forgetAttachmentDraftLoaded(subject: ConversationSubject) = attachmentDraftCoordinator.forgetLoaded(subject)
    override fun clearAttachmentDraft(subject: ConversationSubject) = attachmentDraftCoordinator.clear(subject)
    override fun saveAttachmentDraftChanges(
        subject: ConversationSubject,
        before: AgentChatHomeUiState,
        after: AgentChatHomeUiState,
    ) = attachmentDraftCoordinator.saveChanges(subject, before, after)
    override suspend fun deleteAttachmentDraft(subject: ConversationSubject) = attachmentDraftCoordinator.delete(subject)
    override suspend fun restoreAttachmentDraft(
        subject: ConversationSubject,
        readCurrent: () -> AgentChatHomeUiState?,
        apply: (AgentChatHomeUiState) -> Unit,
    ) = attachmentDraftCoordinator.restore(subject, readCurrent, apply)

    override fun attachImage(uri: String) = attachmentActions.attachImage(uri)
    override fun removePendingImage(id: String) = attachmentActions.removePendingImage(id)
    override fun attachFiles(uris: List<String>) = attachmentActions.attachFiles(uris)
    override fun attachFolder(uri: String) = attachmentActions.attachFolder(uri)
    override fun attachFilePath(path: String) = attachmentActions.attachFilePath(path)
    override fun removePendingFileReference(id: String) = attachmentActions.removePendingFileReference(id)
    override fun attachSharedUris(request: IncomingShareRequest) = attachmentActions.attachSharedUris(request)
}

internal interface StreamRuntimeGateway {
    suspend fun reviewRetry(conversationId: String, originalRunId: String, notice: SystemNoticeCode): io.github.mangi.nexo.application.conversation.RetryReview? =
        io.github.mangi.nexo.application.conversation.RetryReview.UNKNOWN
    suspend fun cancelRun(runId: String)
    suspend fun controlRun(runId: String, command: String): Boolean = false
    fun queryActiveRuns(): AgentRuntimeClient.ActiveRunsQuery = AgentRuntimeClient.ActiveRunsQuery.Unavailable
    fun ackResult(runId: String): Boolean
    suspend fun saveOwnerGoal(conversationId: String, runId: String?, edit: OwnerGoalEdit)
    suspend fun generateAutoTitle(
        config: ModelConfig,
        prompt: String,
        reply: String,
        onDeviceOnly: Boolean,
    ): String?
    fun isBackupOperationActive(): Boolean
    fun showToastRes(resId: Int, long: Boolean)
}

internal class AndroidStreamRuntimeGateway(
    private val appContext: Context,
) : StreamRuntimeGateway {
    private val autoTitleGenerator = AutomaticTitleGenerator()

    override suspend fun reviewRetry(conversationId: String, originalRunId: String, notice: SystemNoticeCode) =
        io.github.mangi.nexo.application.conversation.ManualRetryReview.inspect(appContext, conversationId, originalRunId, notice)

    override suspend fun cancelRun(runId: String) {
        AgentRuntimeClient(appContext, AndroidAgentLogger).cancelRun(runId)
    }

    override suspend fun controlRun(runId: String, command: String): Boolean =
        runInterruptible(Dispatchers.IO) { AgentRuntimeClient(appContext, AndroidAgentLogger).controlRun(runId, command) }

    override fun queryActiveRuns(): AgentRuntimeClient.ActiveRunsQuery =
        AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns()

    override fun ackResult(runId: String): Boolean =
        AgentRuntimeClient(appContext, AndroidAgentLogger).ackResult(runId)

    override suspend fun saveOwnerGoal(conversationId: String, runId: String?, edit: OwnerGoalEdit) {
        runInterruptible(Dispatchers.IO) {
            AgentRuntimeClient(appContext, AndroidAgentLogger).saveOwnerGoal(conversationId, runId, edit)
        }
    }

    override suspend fun generateAutoTitle(
        config: ModelConfig,
        prompt: String,
        reply: String,
        onDeviceOnly: Boolean,
    ): String? {
        val bg = NexoModelCatalog.resolveBackgroundLightConfig(BackgroundLightSubtask.TITLE_GENERATION, config)
            ?: return null
        val titleConfig = if (onDeviceOnly && !bg.isEmbeddedLocalTextModel()) config else bg
        return autoTitleGenerator.generate(titleConfig, prompt, reply, onDeviceOnly)
    }

    override fun isBackupOperationActive(): Boolean = NexoBackupOperations.dataOperationActive

    override fun showToastRes(resId: Int, long: Boolean) {
        NexoNotice.show(appContext, resId, if (long) NexoNotice.LONG else NexoNotice.SHORT)
    }
}

internal interface SearchArchiveGateway {
    suspend fun searchPersisted(query: String, matchingNoticeCodes: List<SystemNoticeCode>): Set<String>
    suspend fun archiveConversation(conversationId: String)
    suspend fun restoreConversation(conversationId: String)
    suspend fun listArchivedExternalRuns(): List<AgentRunArchiveStore.ArchivedRun>
    suspend fun removeArchivedExternalRun(runId: String)
    suspend fun loadAllMessages(conversationId: String): List<AgentChatMessageUi>
    fun noticeText(code: SystemNoticeCode): String
    fun unnamedTitle(): String
    fun persistenceFailedMessage(): String
    fun exportLabels(noticeText: (SystemNoticeCode) -> String): ConversationMarkdownExporter.Labels
    suspend fun exportBackup(
        output: OutputStream,
        password: String?,
        onProgress: (NexoBackupProgress) -> Unit,
        options: NexoBackupOptions,
        isLocallyBusy: suspend () -> Boolean,
        awaitPendingSaves: suspend () -> Unit,
    ): NexoBackupSummary
    suspend fun importBackup(
        input: InputStream,
        password: String?,
        onPhase: (String) -> Unit,
        isLocallyBusy: suspend () -> Boolean,
        pauseForRestore: () -> Job?,
        resumeAfterRestore: () -> Unit,
        loadMutex: Mutex,
        reloadAfterBackup: suspend () -> Unit,
        persistFallback: suspend () -> Unit,
    ): NexoBackupSummary
    suspend fun importEtaBackup(
        input: InputStream,
        password: String?,
        onPhase: (String) -> Unit,
        isLocallyBusy: suspend () -> Boolean,
        pauseForRestore: () -> Job?,
        resumeAfterRestore: () -> Unit,
        loadMutex: Mutex,
        reloadAfterBackup: suspend () -> Unit,
        persistFallback: suspend () -> Unit,
    ): NexoBackupSummary}

internal class AndroidSearchArchiveGateway(
    private val appContext: Context,
) : SearchArchiveGateway {
    override suspend fun searchPersisted(
        query: String,
        matchingNoticeCodes: List<SystemNoticeCode>,
    ): Set<String> = AgentConversationStore.searchConversationIds(appContext, query, matchingNoticeCodes)

    override suspend fun archiveConversation(conversationId: String) {
        ConversationExtensionRepository.archiveConversation(appContext, conversationId, reason = MANUAL_ARCHIVE_REASON)
    }

    override suspend fun restoreConversation(conversationId: String) {
        ConversationExtensionRepository.restoreConversation(appContext, conversationId)
    }

    override suspend fun listArchivedExternalRuns(): List<AgentRunArchiveStore.ArchivedRun> =
        AgentRunArchiveStore.list(appContext).filter { AgentExternalArchivePayload.from(it.handoff.payload) != null }

    override suspend fun removeArchivedExternalRun(runId: String) = AgentRunArchiveStore.remove(appContext, runId)

    override suspend fun loadAllMessages(conversationId: String): List<AgentChatMessageUi> =
        AgentConversationStore.loadAllMessages(appContext, conversationId)

    override fun noticeText(code: SystemNoticeCode): String = appContext.getString(
        when (code) {
            SystemNoticeCode.Stopped -> R.string.system_notice_stopped
            SystemNoticeCode.EmptyResult -> R.string.system_notice_empty_result
            SystemNoticeCode.ContextCompaction -> R.string.context_compaction
            SystemNoticeCode.AccessibilityWaiting -> R.string.accessibility_wait_title
            SystemNoticeCode.ModelRetry -> R.string.system_notice_model_retry
            SystemNoticeCode.RuntimeFailed -> R.string.system_notice_runtime_failed
            SystemNoticeCode.ApprovalWaiting -> R.string.system_notice_approval_waiting
            SystemNoticeCode.Interrupted -> R.string.system_notice_interrupted
        },
    )

    override fun unnamedTitle(): String = appContext.getString(R.string.conversation_unnamed)
    override fun persistenceFailedMessage(): String = appContext.getString(R.string.conversation_persistence_failed)

    override fun exportLabels(noticeText: (SystemNoticeCode) -> String): ConversationMarkdownExporter.Labels =
        ConversationMarkdownExporter.Labels(
            user = appContext.getString(R.string.conversation_export_user),
            assistant = appContext.getString(R.string.conversation_export_assistant),
            thinking = appContext.getString(R.string.conversation_export_thinking),
            toolLineFormat = appContext.getString(R.string.conversation_export_tool_line),
            toolsLineFormat = appContext.getString(R.string.conversation_export_tools_line),
            argumentsFormat = appContext.getString(R.string.conversation_export_tool_arguments),
            resultFormat = appContext.getString(R.string.conversation_export_tool_result),
            imagesFormat = appContext.getString(R.string.conversation_export_images),
            toolStatusRunning = appContext.getString(R.string.tool_status_running),
            toolStatusSuccess = appContext.getString(R.string.tool_status_success),
            toolStatusFailed = appContext.getString(R.string.tool_status_failed),
            toolStatusUnknown = appContext.getString(R.string.tool_status_unknown),
            noticeStopped = noticeText(SystemNoticeCode.Stopped),
            noticeEmptyResult = noticeText(SystemNoticeCode.EmptyResult),
            noticeModelRetry = noticeText(SystemNoticeCode.ModelRetry),
            noticeContextCompaction = noticeText(SystemNoticeCode.ContextCompaction),
            noticeAccessibility = noticeText(SystemNoticeCode.AccessibilityWaiting),
            accessibilityPhases = AccessibilityWaitPhase.entries.associate {
                it.wireValue to appContext.getString(it.textResource())
            },
            noticeRuntimeFailed = noticeText(SystemNoticeCode.RuntimeFailed),
            noticeInterrupted = noticeText(SystemNoticeCode.Interrupted),
            noticeApprovalWaiting = noticeText(SystemNoticeCode.ApprovalWaiting),
        )

    override suspend fun exportBackup(
        output: OutputStream,
        password: String?,
        onProgress: (NexoBackupProgress) -> Unit,
        options: NexoBackupOptions,
        isLocallyBusy: suspend () -> Boolean,
        awaitPendingSaves: suspend () -> Unit,
    ): NexoBackupSummary = NexoBackupOperations.exclusive(backup = true) {
        NexoBackupOperations.requireIdle(appContext)
        onProgress(NexoBackupProgress("checking_runtime"))
        if (isLocallyBusy()) throw IllegalStateException("请先停止正在运行的 Agent 任务再导出完整备份")
        when (val active = runInterruptible(Dispatchers.IO) { AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns() }) {
            is AgentRuntimeClient.ActiveRunsQuery.Known -> if (active.runIds.isNotEmpty()) {
                throw IllegalStateException("请先停止正在运行的 Agent 任务再导出完整备份")
            }
            AgentRuntimeClient.ActiveRunsQuery.Unavailable ->
                throw IllegalStateException("无法确认 Agent Runtime 状态，请稍后重试")
        }
        awaitPendingSaves()
        NexoBackupOperations.export(appContext, output, password, options, onProgress)
    }

    override suspend fun importBackup(
        input: InputStream,
        password: String?,
        onPhase: (String) -> Unit,
        isLocallyBusy: suspend () -> Boolean,
        pauseForRestore: () -> Job?,
        resumeAfterRestore: () -> Unit,
        loadMutex: Mutex,
        reloadAfterBackup: suspend () -> Unit,
        persistFallback: suspend () -> Unit,
    ): NexoBackupSummary = NexoBackupOperations.exclusive(backup = true) {
        NexoBackupOperations.requireIdle(appContext)
        onPhase("checking_runtime")
        if (isLocallyBusy()) throw IllegalStateException("请先停止正在运行的 Agent 任务")
        when (val active = withContext(Dispatchers.IO) { AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns() }) {
            is AgentRuntimeClient.ActiveRunsQuery.Known -> if (active.runIds.isNotEmpty()) {
                throw IllegalStateException("请先停止正在运行的 Agent 任务")
            }
            AgentRuntimeClient.ActiveRunsQuery.Unavailable ->
                throw IllegalStateException("无法确认 Agent Runtime 状态，请稍后重试")
        }
        val pendingPersistence = pauseForRestore()
        var imported = false
        var reloaded = false
        try {
            pendingPersistence?.join()
            loadMutex.withLock {
                try {
                    val summary = NexoFullBackupArchive.import(
                        context = appContext,
                        input = input,
                        password = password,
                        onCommitted = { imported = true },
                        onPhase = onPhase,
                    )
                    if (!summary.restartRequired) {
                        reloadAfterBackup()
                        reloaded = true
                    }
                    summary
                } catch (failure: Throwable) {
                    if (imported && !reloaded) {
                        try {
                            withContext(NonCancellable) { reloadAfterBackup() }
                            reloaded = true
                        } catch (reloadFailure: Throwable) {
                            failure.addSuppressed(reloadFailure)
                        }
                    }
                    throw failure
                }
            }
        } finally {
            if (!imported || reloaded) resumeAfterRestore()
            if (!imported) withContext(Dispatchers.Main.immediate + NonCancellable) { persistFallback() }
        }
    }

    override suspend fun importEtaBackup(
        input: InputStream,
        password: String?,
        onPhase: (String) -> Unit,
        isLocallyBusy: suspend () -> Boolean,
        pauseForRestore: () -> Job?,
        resumeAfterRestore: () -> Unit,
        loadMutex: Mutex,
        reloadAfterBackup: suspend () -> Unit,
        persistFallback: suspend () -> Unit,
    ): NexoBackupSummary = NexoBackupOperations.exclusive(backup = true) {
        NexoBackupOperations.requireIdle(appContext)
        onPhase("checking_runtime")
        if (isLocallyBusy()) throw IllegalStateException("请先停止正在运行的 Agent 任务")
        when (val active = withContext(Dispatchers.IO) { AgentRuntimeClient(appContext, AndroidAgentLogger).queryActiveRuns() }) {
            is AgentRuntimeClient.ActiveRunsQuery.Known -> if (active.runIds.isNotEmpty()) throw IllegalStateException("请先停止正在运行的 Agent 任务")
            AgentRuntimeClient.ActiveRunsQuery.Unavailable -> throw IllegalStateException("无法确认 Agent Runtime 状态，请稍后重试")
        }
        val pendingPersistence = pauseForRestore()
        var imported = false
        var reloaded = false
        try {
            pendingPersistence?.join()
            loadMutex.withLock {
                try {
                    val summary = EtaBackupMigration.import(appContext, input, password,
                        onCommitted = { imported = true }, onPhase = onPhase)
                    reloadAfterBackup()
                    reloaded = true
                    summary
                } catch (failure: Throwable) {
                    if (imported && !reloaded) try {
                        withContext(NonCancellable) { reloadAfterBackup() }
                        reloaded = true
                    } catch (reloadFailure: Throwable) { failure.addSuppressed(reloadFailure) }
                    throw failure
                }
            }
        } finally {
            if (!imported || reloaded) resumeAfterRestore()
            if (!imported) withContext(Dispatchers.Main.immediate + NonCancellable) { persistFallback() }
        }
    }}

internal object ConversationMessageRevisionBuilder {
    fun buildRoleplayEditState(homeState: AgentChatHomeUiState, messageId: String): AgentChatHomeUiState? {
        if (messageId !in homeState.roleplayMessages.links) return null
        val content = when (val message = homeState.messages.firstOrNull { it.id == messageId }) {
            is UserMessageUi -> message.content
            is AgentMessageUi -> message.content
            else -> return null
        }
        return homeState.copy(
            input = content,
            pendingImages = emptyList(),
            pendingFileReferences = emptyList(),
            messageEdit = MessageEditUiState(
                messageId, homeState.input, homeState.pendingImages,
                homeState.pendingFileReferences, hasLaterTurns = false, preserveFollowingMessages = true,
            ),
        )
    }

    fun buildStandardEditState(
        homeState: AgentChatHomeUiState,
        boundary: AgentConversationRevisionReducer.Boundary,
    ): AgentChatHomeUiState {
        val images = boundary.userMessage.images.mapIndexed { index, dataUrl ->
            PendingImageUi("edit-${boundary.userMessage.id}-$index", dataUrl, dataUrl, dataUrl.imageMimeType())
        }
        val parsedPrompt = AgentFileReferencePromptCodec.parse(boundary.userMessage.content)
        val fileReferences = parsedPrompt.references.mapIndexed { index, reference ->
            PendingFileReferenceUi("edit-${boundary.userMessage.id}-file-$index", reference)
        }
        return homeState.copy(
            input = parsedPrompt.request,
            pendingImages = images,
            pendingFileReferences = fileReferences,
            messageEdit = MessageEditUiState(
                targetMessageId = boundary.userMessage.id,
                previousInput = homeState.input,
                previousImages = homeState.pendingImages,
                previousFileReferences = homeState.pendingFileReferences,
                hasLaterTurns = boundary.laterTurnCount > 0,
            ),
        )
    }

    fun buildGreetingDeleteState(homeState: AgentChatHomeUiState, messageId: String): AgentChatHomeUiState? {
        val originalId = homeState.roleplayMessages.links[messageId]?.transcriptMessageId ?: return null
        val updated = homeState.copy(
            messages = homeState.messages.filterNot { it.id == messageId },
            journal = homeState.journal.filterNot { it.messageId == originalId },
            history = homeState.history.filterNot { it.messageId == originalId || it.contextSummary },
            roleplayMessages = homeState.roleplayMessages.copy(
                links = homeState.roleplayMessages.links - messageId,
                revisions = homeState.roleplayMessages.revisions - messageId,
            ),
        )
        val history = RoleplayConversationReducer.projectJournal(updated) ?: return null
        return updated.copy(history = history)
    }

    fun buildRoleplayRegenerateParams(
        conversationId: String,
        homeState: AgentChatHomeUiState,
        messageId: String,
    ): RunLaunchParams? {
        val target = homeState.messages.filterIsInstance<AgentMessageUi>().firstOrNull { it.id == messageId } ?: return null
        val prefix = RoleplayConversationReducer.rewriteHistory(homeState, messageId) ?: return null
        val runId = "run-${UUID.randomUUID()}"
        return RunLaunchParams(
            conversationId = conversationId,
            runId = runId,
            prompt = target.content,
            images = emptyList(),
            history = prefix,
            userHistoryMessage = null,
            messages = homeState.messages,
            state = homeState.copy(
                roleplayMessages = homeState.roleplayMessages.copy(
                    pendingRewrites = homeState.roleplayMessages.pendingRewrites + (runId to messageId),
                ),
            ),
            reasoningEffort = homeState.reasoningEffort,
            operation = AgentRuntimeWire.OP_REWRITE_REPLY,
            rewriteTargetMessageId = messageId,
        )
    }

    fun buildStandardRegenerateParams(
        conversationId: String,
        homeState: AgentChatHomeUiState,
        boundary: AgentConversationRevisionReducer.Boundary,
    ): RunLaunchParams {
        val images = boundary.userMessage.images.mapIndexed { index, dataUrl ->
            PendingImageUi("regenerate-${boundary.userMessage.id}-$index", dataUrl, dataUrl, dataUrl.imageMimeType())
        }
        val userHistoryMessage = AgentConversationCodec.durableUserMessage(
            text = boundary.userMessage.content,
            images = images.toHistoryImages(),
        ).copy(messageId = boundary.userMessage.id)
        return RunLaunchParams(
            conversationId = conversationId,
            runId = "run-${UUID.randomUUID()}",
            prompt = boundary.userMessage.content,
            images = images,
            history = boundary.historyPrefix,
            userHistoryMessage = userHistoryMessage,
            messages = homeState.messages.take(boundary.userMessageIndex + 1),
            state = homeState.copy(history = boundary.historyPrefix, journal = boundary.journalPrefix),
            reasoningEffort = homeState.reasoningEffort,
            sourcePluginIds = boundary.sourcePluginIds,
            sourcePluginRequestIds = boundary.sourcePluginRequestIds,
        )
    }
}
