package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferencePolicy
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.application.prompt.PreparedPromptPreset
import io.github.mangi.nexo.application.prompt.PresetUnavailable
import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ConversationDraft
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.MessageEditUiState
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import io.github.mangi.nexo.ui.model.QueuedMessageUi
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.ui.chat.ChatAttachmentIntake
import io.github.zhh_lgtm.nexo.run.ChatSubmission
import io.github.zhh_lgtm.nexo.run.ChatSubmissionDelivery
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ComposerDraftUiState(
    val conversationId: String? = null,
    val inputText: String = "",
    val inputSyncVersion: Int = 0,
    val pendingImages: List<PendingImageUi> = emptyList(),
    val pendingFileReferences: List<PendingFileReferenceUi> = emptyList(),
    val queuedMessages: List<QueuedMessageUi> = emptyList(),
    val messageEdit: MessageEditUiState? = null,
    val hasPendingQueueCommit: Boolean = false,
)

internal fun isFirstOrdinaryDraft(id: String?, state: AgentChatHomeUiState): Boolean =
    id?.startsWith("draft-") == true && state.messages.isEmpty() && state.history.isEmpty() &&
        !state.hasEarlierMessages && state.roleplay == null

/**
 * Narrow StateFlow store owning composer input sync, attachment drafts, shared content intake,
 * plugin drafts, queued message lifecycle (enqueue/steer/recall/remove/dispatch), and
 * in-flight supplement delivery receipts.
 */
internal class ComposerDraftStore(
    private val scope: CoroutineScope,
    val attachmentIntake: ChatAttachmentIntake,
    private val readSelectedConversationId: () -> String?,
    private val readHomeState: () -> AgentChatHomeUiState,
    private val readConversation: (String) -> AgentChatHomeUiState?,
    private val readConversationTitle: (String) -> String?,
    private val isPendingDelete: (String?) -> Boolean,
    private val isPendingGoalEdit: (String?) -> Boolean,
    private val activeRunIdForConversation: (String) -> String?,
    private val isRunStopRequested: (String) -> Boolean,
    private val conversationIdForRun: (String) -> String?,
    private val ownedAutoTitleFallback: (String) -> String?,
    private val cancelAutoTitleJob: (String) -> Unit,
    private val recordAutoTitleFallback: (String, String) -> Unit,
    private val invalidateAutoTitle: (String) -> Unit,
    private val uniqueConversationTitle: (String, String) -> String,
    private val defaultConversationTitle: (String, List<AgentFileReference>) -> String,
    private val setSelectedConversationId: (String?) -> Unit,
    private val putConversationTitle: (String, String) -> Unit,
    private val removeConversationTitle: (String) -> Unit,
    private val updateCurrentConversation: (AgentChatHomeUiState, Boolean) -> Unit,
    private val updateConversation: (String, AgentChatHomeUiState, Boolean) -> Unit,
    private val applyLoadedAttachmentDraft: (String?, AgentChatHomeUiState) -> Unit,
    private val moveCurrentDraftToNewConversation: () -> Unit,
    private val createConversation: () -> Unit,
    private val cancelMessageEdit: () -> Unit,
    private val setPaneSelectedConversationId: (String?) -> Unit,
    private val refreshConversationSummaries: () -> Unit,
    private val persistConversations: () -> Deferred<Boolean>,
    private val launchRun: (ComposerLaunchRequest) -> Boolean,
    private val mainImmediateDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    internal lateinit var gateway: ComposerDraftGateway

    private val pendingQueueCommits = mutableMapOf<String, String>()
    private val preparingPresets = mutableSetOf<ConversationSubject>()
    private val deferredQueueDispatch = mutableSetOf<String>()

    private val submissionDelivery = ChatSubmissionDelivery(
        scope = scope,
        isQueued = { conversationId, queueId ->
            readConversation(conversationId)?.queuedMessages?.any { it.id == queueId } == true
        },
        removeAccepted = ::removeAcceptedSupplement,
    )

    private val _state = MutableStateFlow(buildUiState(readSelectedConversationId(), readHomeState()))
    val state: StateFlow<ComposerDraftUiState> = _state.asStateFlow()

    fun syncFromActiveConversation(conversationId: String?, active: AgentChatHomeUiState) {
        _state.value = buildUiState(conversationId, active)
    }

    fun invalidateAttachments() = attachmentIntake.invalidate()
    fun resetAttachmentsForBackup() {
        attachmentIntake.invalidate()
        gateway.resetLoadedAttachmentDrafts()
    }
    fun markDraftLoaded(subject: ConversationSubject) = gateway.markAttachmentDraftLoaded(subject)
    fun forgetDraftLoaded(subject: ConversationSubject) = gateway.forgetAttachmentDraftLoaded(subject)
    fun clearDraft(subject: ConversationSubject) = gateway.clearAttachmentDraft(subject)
    fun saveAttachmentChanges(subject: ConversationSubject, before: AgentChatHomeUiState, after: AgentChatHomeUiState) =
        gateway.saveAttachmentDraftChanges(subject, before, after)
    suspend fun deleteAttachmentDraft(subject: ConversationSubject) = gateway.deleteAttachmentDraft(subject)

    fun restoreAttachmentDraft(conversationId: String? = readSelectedConversationId()) {
        scope.launch { ensureAttachmentDraftLoaded(ConversationSubject.chat(conversationId)) }
    }

    suspend fun ensureAttachmentDraftLoaded(subject: ConversationSubject) {
        val id = subject.id.takeIf { subject.kind != ConversationSubject.Kind.NEW_CHAT }
        gateway.restoreAttachmentDraft(
            subject = subject,
            readCurrent = {
                if (id == null) readHomeState().takeIf { readSelectedConversationId() == null }
                else readConversation(id)
            },
            apply = { next -> applyLoadedAttachmentDraft(id, next) },
        )
    }

    fun attachImage(uri: String) = gateway.attachImage(uri)
    fun removePendingImage(id: String) = gateway.removePendingImage(id)
    fun attachFiles(uris: List<String>) = gateway.attachFiles(uris)
    fun attachFolder(uri: String) = gateway.attachFolder(uri)
    fun attachFilePath(path: String) = gateway.attachFilePath(path)
    fun removePendingFileReference(id: String) = gateway.removePendingFileReference(id)

    fun acceptSharedContent(request: IncomingShareRequest) {
        val selectedId = readSelectedConversationId()
        val currentDraft = gateway.activeDraft(ConversationSubject.chat(selectedId))
        val homeState = readHomeState()
        val canReuseCurrentDraft = currentDraft != null && homeState.isConversationLoaded &&
            homeState.roleplay == null &&
            selectedId?.isReadOnlyExternalArchiveConversation() != true &&
            homeState.messages.isEmpty() &&
            !homeState.hasEarlierMessages &&
            !homeState.isStreaming &&
            !homeState.isCompacting &&
            homeState.messageEdit == null &&
            homeState.input.isBlank() &&
            homeState.pendingImages.isEmpty() &&
            homeState.pendingFileReferences.isEmpty() &&
            homeState.queuedMessages.isEmpty()
        if (!canReuseCurrentDraft) {
            createConversation()
        }
        request.text?.takeIf(String::isNotBlank)?.let { sharedText ->
            val current = readHomeState()
            val mergedInput = when {
                canReuseCurrentDraft && currentDraft.text.isNotBlank() ->
                    currentDraft.text.trimEnd() + "\n" + sharedText
                current.input.isBlank() -> sharedText
                else -> current.input.trimEnd() + "\n" + sharedText
            }
            updateCurrentConversation(
                current.copy(
                    input = mergedInput,
                    inputSyncVersion = current.inputSyncVersion + 1,
                    focusInputOnSync = false,
                ),
                false,
            )
        }
        gateway.attachSharedUris(request)
    }

    /** External input is a one-shot handoff; local editing belongs to the draft repository. */
    fun consumeInputSync(conversationId: String?, version: Int, text: String) {
        val homeState = readHomeState()
        if (readSelectedConversationId() != conversationId || homeState.inputSyncVersion != version ||
            homeState.messageEdit != null || homeState.input != text || text.isEmpty()
        ) return
        updateCurrentConversation(homeState.copy(input = ""), false)
    }

    suspend fun insertPluginDraft(
        expectedConversation: String?,
        text: String,
        sourcePluginId: String? = null,
        sourcePluginRequestId: String? = null,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = withContext(mainImmediateDispatcher) {
        if (readSelectedConversationId() != expectedConversation || readHomeState().messageEdit != null) {
            return@withContext false
        }
        gateway.insertExternalDraft(
            ConversationSubject.chat(expectedConversation),
            text,
            sourcePluginId,
            sourcePluginRequestId,
        ) {
            stillCurrent() && readSelectedConversationId() == expectedConversation && readHomeState().messageEdit == null
        }
    }

    suspend fun pluginDraft(expectedConversation: String?): String? = withContext(mainImmediateDispatcher) {
        if (readSelectedConversationId() != expectedConversation || readHomeState().messageEdit != null) {
            return@withContext null
        }
        val draft = gateway.loadPluginDraft(ConversationSubject.chat(expectedConversation))
        draft?.text?.takeIf { readSelectedConversationId() == expectedConversation }
    }

    fun sendCurrentMessage(submittedText: String? = null): Boolean =
        submitOrQueueCurrentMessage(submittedText = submittedText, immediateInterrupt = false)

    fun interruptAndSendCurrentMessage(submittedText: String? = null): Boolean =
        submitOrQueueCurrentMessage(submittedText = submittedText, immediateInterrupt = true)

    fun submitComposerMessage(text: String, interrupt: Boolean, onSettled: (Boolean) -> Unit) {
        val subject = ConversationSubject.chat(readSelectedConversationId())
        val current = readHomeState()
        val draft = gateway.activeDraft(subject)?.takeIf { current.messageEdit == null && it.text == text }
        val preset = draft?.preset
        if (preset != null) {
            if (current.isStreaming || current.isCompacting || !preparingPresets.add(subject)) {
                gateway.showToastText("请等当前任务结束后再使用模板")
                onSettled(false)
                return
            }
            val owner = attachmentIntake.capture()
            scope.launch {
                var accepted = false
                try {
                    val prepared = gateway.preparePreset(preset, text)
                    val live = readHomeState()
                    if (!attachmentIntake.isCurrent(owner) || ConversationSubject.chat(readSelectedConversationId()) != subject ||
                        gateway.activeDraft(subject) != draft || live.isStreaming || live.isCompacting || live.messageEdit != null ||
                        live.pendingImages != current.pendingImages || live.pendingFileReferences != current.pendingFileReferences ||
                        live.workflowMode != current.workflowMode
                    ) return@launch
                    if (prepared.request.isBlank() && prepared.files.isEmpty() && live.pendingImages.isEmpty() &&
                        live.pendingFileReferences.isEmpty()
                    ) {
                        gateway.showToastText("请补充本轮要求")
                        return@launch
                    }
                    accepted = submitOrQueueCurrentMessage(text, interrupt, prepared.copy(mode = preset.mode))
                } catch (error: CancellationException) {
                    throw error
                } catch (error: PresetUnavailable) {
                    gateway.showToastText(error.message ?: "模板不可用")
                } catch (_: Exception) {
                    gateway.showToastText("无法读取模板资料，请检查授权后重试")
                } finally {
                    preparingPresets.remove(subject)
                    onSettled(accepted)
                }
            }
            return
        }
        var queuedReceipt: Deferred<Boolean>? = null
        val accepted = submitOrQueueCurrentMessage(text, interrupt) { queuedReceipt = it }
        val receipt = queuedReceipt
        if (receipt == null) onSettled(accepted)
        else scope.launch { onSettled(receipt.await()) }
    }

    fun steerQueuedMessage(id: String) {
        val homeState = readHomeState()
        val selectedId = readSelectedConversationId()
        if (!homeState.isConversationLoaded || isPendingGoalEdit(selectedId) || selectedId in pendingQueueCommits) return
        val (nextState, promoted) = AgentMessageQueueReducer.promoteToInterrupt(homeState, id)
        if (promoted == null) return
        if (nextState.isStreaming && !nextState.isCompacting) {
            updateCurrentConversation(nextState, false)
            val saved = persistConversations()
            scope.launch {
                if (saved.await()) submitChatSupplement(selectedId, promoted)
            }
        } else if (!nextState.isStreaming && !nextState.isCompacting) {
            dispatchQueuedMessage(selectedId, promoted)
        }
    }

    fun recallQueuedMessage(id: String, currentDraftText: String) {
        val homeState = readHomeState()
        val conversationId = readSelectedConversationId()
        if (!homeState.isConversationLoaded || submissionDelivery.isPending(id) || conversationId in pendingQueueCommits) return
        val nextState = AgentMessageQueueReducer.recallToDraft(
            state = homeState,
            currentInputText = currentDraftText,
            id = id,
        ) ?: return
        if (conversationId == null) return
        val subject = ConversationSubject.chat(conversationId)
        val currentDraft = gateway.activeDraft(subject)
        val recalled = homeState.queuedMessages.firstOrNull { it.id == id }
        val savedDraft = gateway.saveRecalledDraft(
            subject,
            ConversationDraft(
                nextState.input,
                sourcePluginIds = currentDraft?.sourcePluginIds.orEmpty() + recalled?.sourcePluginIds.orEmpty(),
                sourcePluginRequestIds = currentDraft?.sourcePluginRequestIds.orEmpty() + recalled?.sourcePluginRequestIds.orEmpty(),
            ),
        )
        val savedAttachments = gateway.saveRecalledAttachments(
            subject,
            ConversationAttachments(
                nextState.pendingImages,
                nextState.pendingFileReferences,
                nextState.selectedSkillIds,
            ),
        )
        pendingQueueCommits[conversationId] = id
        publishCurrentState()
        updateConversation(conversationId, nextState.copy(queuedMessages = homeState.queuedMessages), false)
        scope.launch {
            try {
                savedDraft.await()
                savedAttachments.await()
                val current = readConversation(conversationId) ?: return@launch
                updateConversation(conversationId, AgentMessageQueueReducer.remove(current, id), false)
                persistConversations()
                pendingQueueCommits.remove(conversationId)
                publishCurrentState()
                if (deferredQueueDispatch.remove(id)) {
                    readConversation(conversationId)?.queuedMessages?.firstOrNull()
                        ?.let { dispatchQueuedMessage(conversationId, it) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Queued message recall failed: type=${failure.safeLogType()}")
                gateway.showToastRes(R.string.conversation_persistence_failed, long = true)
            } finally {
                pendingQueueCommits.remove(conversationId)
                deferredQueueDispatch.remove(id)
                publishCurrentState()
            }
        }
    }

    fun removeQueuedMessage(id: String) {
        val homeState = readHomeState()
        if (!homeState.isConversationLoaded || submissionDelivery.isPending(id) ||
            readSelectedConversationId() in pendingQueueCommits
        ) return
        val nextState = AgentMessageQueueReducer.remove(homeState, id)
        if (nextState !== homeState) {
            updateCurrentConversation(nextState, false)
            persistConversations()
        }
    }

    fun submitOrQueueCurrentMessage(
        submittedText: String?,
        immediateInterrupt: Boolean,
        prepared: PreparedPromptPreset? = null,
        onQueuedCommit: (Deferred<Boolean>) -> Unit = {},
    ): Boolean {
        val selectedId = readSelectedConversationId()
        if (selectedId in pendingQueueCommits) return false
        val homeState = readHomeState()
        val raw = (submittedText ?: homeState.input).trim()
        val prompt = prepared?.request ?: raw
        val submittedDraft = if (homeState.messageEdit != null || raw.isEmpty()) null else {
            val subject = ConversationSubject.chat(selectedId)
            gateway.activeDraft(subject)?.takeIf { it.text.trim() == raw } ?: gateway.cachedDraft(subject, raw)
        }
        val pendingImages = homeState.pendingImages
        val pendingFileReferences = if (prepared == null) homeState.pendingFileReferences else {
            (homeState.pendingFileReferences + prepared.files.map {
                PendingFileReferenceUi("file-${UUID.randomUUID()}", it)
            }).distinctBy { it.reference.absolutePath }
        }
        val route = ChatSubmission.route(
            loaded = homeState.isConversationLoaded,
            compacting = homeState.isCompacting,
            deleting = isPendingDelete(selectedId),
            hasContent = prompt.isNotBlank() || pendingImages.isNotEmpty() || pendingFileReferences.isNotEmpty(),
            streaming = homeState.isStreaming,
            preserveFollowingMessages = homeState.messageEdit?.preserveFollowingMessages == true,
        ) {
            AgentFileReferencePolicy.canSend(
                pendingFileReferences.map { it.reference },
                terminalToolsEnabled = gateway.isTerminalToolsEnabled(),
            )
        }
        if (route == ChatSubmission.Route.REJECT) return false
        if (route == ChatSubmission.Route.EDIT_IN_PLACE) {
            val edit = homeState.messageEdit ?: return false
            val updated = RoleplayConversationReducer.edit(homeState, edit.targetMessageId, prompt) ?: return false
            updateCurrentConversation(
                updated.copy(
                    input = edit.previousInput,
                    pendingImages = edit.previousImages,
                    pendingFileReferences = edit.previousFileReferences,
                    messageEdit = null,
                ),
                true,
            )
            refreshConversationSummaries()
            persistConversations()
            return true
        }
        if (route == ChatSubmission.Route.FILES_UNAVAILABLE) {
            gateway.showToastRes(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c, long = false)
            return false
        }

        if (route == ChatSubmission.Route.ENQUEUE) {
            val conversationId = selectedId ?: return false
            val queued = QueuedMessageUi(
                id = "queue-${UUID.randomUUID()}",
                content = prompt,
                pendingImages = pendingImages,
                pendingFileReferences = pendingFileReferences,
                immediateInterrupt = immediateInterrupt,
                selectedSkillIds = homeState.selectedSkillIds,
                sourcePluginIds = submittedDraft?.sourcePluginIds.orEmpty(),
                sourcePluginRequestIds = submittedDraft?.sourcePluginRequestIds.orEmpty(),
            )
            val previous = homeState
            val next = AgentMessageQueueReducer.enqueue(previous, queued)
            pendingQueueCommits[conversationId] = queued.id
            publishCurrentState()
            updateConversation(conversationId, previous.copy(queuedMessages = next.queuedMessages), false)
            val saved = persistConversations()
            onQueuedCommit(scope.async {
                val durable = try {
                    saved.await()
                } finally {
                    pendingQueueCommits.remove(conversationId)
                    publishCurrentState()
                }
                val dispatchRequested = deferredQueueDispatch.remove(queued.id)
                val current = readConversation(conversationId) ?: return@async durable
                if (!durable) {
                    val reverted = if (current.queuedMessages === next.queuedMessages) {
                        current.copy(queuedMessages = previous.queuedMessages)
                    } else AgentMessageQueueReducer.remove(current, queued.id)
                    updateConversation(conversationId, reverted, false)
                    persistConversations()
                    gateway.showToastRes(R.string.conversation_persistence_failed, long = true)
                    return@async false
                }
                if (current.pendingImages == pendingImages && current.pendingFileReferences == pendingFileReferences &&
                    current.messageEdit == previous.messageEdit
                ) {
                    updateConversation(
                        conversationId,
                        current.copy(
                            pendingImages = emptyList(),
                            pendingFileReferences = emptyList(),
                            messageEdit = null,
                        ),
                        false,
                    )
                }
                if (dispatchRequested) dispatchQueuedMessage(conversationId, queued)
                else if (immediateInterrupt) submitChatSupplement(conversationId, queued)
                true
            })
            return true
        }

        val edit = homeState.messageEdit
        if (edit == null && selectedId?.isReadOnlyExternalArchiveConversation() == true) {
            moveCurrentDraftToNewConversation()
        }

        val currentHome = readHomeState()
        val editBoundary = edit?.let { AgentConversationRevisionReducer.boundary(currentHome, it.targetMessageId) }
        if (edit != null && editBoundary == null) {
            cancelMessageEdit()
            return false
        }

        val originalId = readSelectedConversationId()
        val wasNew = originalId == null
        val firstDraft = isFirstOrdinaryDraft(originalId, currentHome)
        val conversationId = originalId ?: newConversationId()
        val binding = prepared?.let {
            gateway.bindPreset(it.template, conversationId) ?: run {
                gateway.showToastText("模板已更改或无法绑定，请重新选择")
                return false
            }
        }
        var defaultBinding: PromptTemplateStore.SubmissionBinding? = null
        if ((wasNew || firstDraft) && binding == null) {
            val previous = gateway.promptBinding(conversationId)
            if (!gateway.bindNewConversationDefault(conversationId)) {
                gateway.showToastText("无法保存新会话的默认提示词，请检查提示词设置后重试。", long = true)
                return false
            }
            val current = gateway.promptBinding(conversationId)
            if (previous == null && current != null) {
                defaultBinding = PromptTemplateStore.SubmissionBinding(current, null)
            }
        }
        if (wasNew) {
            setSelectedConversationId(conversationId)
            gateway.markAttachmentDraftLoaded(ConversationSubject.chat(conversationId))
        }
        val previousTitle = readConversationTitle(conversationId)
        var accepted = false
        try {
            accepted = dispatchMessageToConversation(
                conversationId = conversationId,
                state = prepared?.mode?.let { currentHome.copy(workflowMode = it) } ?: currentHome,
                prompt = prompt,
                pendingImages = pendingImages,
                pendingFileReferences = pendingFileReferences,
                editBoundary = editBoundary,
                selectedSkillIds = currentHome.selectedSkillIds,
                sourcePluginIds = submittedDraft?.sourcePluginIds.orEmpty(),
                sourcePluginRequestIds = submittedDraft?.sourcePluginRequestIds.orEmpty(),
            )
        } finally {
            if (!accepted && binding != null && !gateway.rollbackPreset(binding)) {
                gateway.showToastText("未发出，原模板绑定未能恢复，请检查指令注入")
            }
            if (!accepted && (wasNew || firstDraft)) {
                invalidateAutoTitle(conversationId)
                if (wasNew) {
                    setSelectedConversationId(null)
                    gateway.forgetAttachmentDraftLoaded(ConversationSubject.chat(conversationId))
                }
                if (previousTitle == null) removeConversationTitle(conversationId)
                else putConversationTitle(conversationId, previousTitle)
                if (defaultBinding != null && !gateway.rollbackPreset(defaultBinding)) {
                    AndroidAgentLogger.warn("New conversation prompt binding rollback failed")
                }
            }
        }
        if (accepted && wasNew) gateway.clearAttachmentDraft(ConversationSubject.chat(null))
        return accepted
    }

    fun dispatchQueuedMessage(conversationId: String?, item: QueuedMessageUi) {
        val targetConversationId = conversationId ?: return
        if (isPendingDelete(targetConversationId)) return
        val state = readConversation(targetConversationId) ?: return
        if (state.isStreaming || state.isCompacting) return
        if (state.queuedMessages.none { it.id == item.id }) return
        if (pendingQueueCommits[targetConversationId] == item.id) {
            deferredQueueDispatch += item.id
            return
        }
        val messageId = "user-${item.id}"
        if (state.messages.any { it.id == messageId }) {
            updateConversation(targetConversationId, AgentMessageQueueReducer.remove(state, item.id), false)
            persistConversations()
            return
        }
        val dispatchState = AgentMessageQueueReducer.stateForDispatch(
            state, item, terminalToolsEnabled = gateway.isTerminalToolsEnabled(),
        )
        if (dispatchState == null) {
            gateway.showToastRes(R.string.state_ui_file_path_reference_requires_opening_the_termina_deca4c, long = false)
            return
        }
        dispatchMessageToConversation(
            conversationId = targetConversationId,
            state = dispatchState,
            prompt = item.content,
            pendingImages = item.pendingImages,
            pendingFileReferences = item.pendingFileReferences,
            editBoundary = null,
            preserveCurrentDraft = true,
            selectedSkillIds = item.selectedSkillIds,
            messageId = messageId,
            sourcePluginIds = item.sourcePluginIds,
            sourcePluginRequestIds = item.sourcePluginRequestIds,
        )
    }

    fun dispatchMessageToConversation(
        conversationId: String,
        state: AgentChatHomeUiState,
        prompt: String,
        pendingImages: List<PendingImageUi>,
        pendingFileReferences: List<PendingFileReferenceUi>,
        editBoundary: AgentConversationRevisionReducer.Boundary?,
        preserveCurrentDraft: Boolean = false,
        selectedSkillIds: List<String> = state.selectedSkillIds,
        messageId: String? = null,
        sourcePluginIds: Set<String> = emptySet(),
        sourcePluginRequestIds: Set<String> = emptySet(),
    ): Boolean {
        if (messageId != null && state.messages.any { it.id == messageId }) return false
        val runId = messageId?.takeIf { it.startsWith("user-queue-") }
            ?.removePrefix("user-queue-")?.let { "run-$it" } ?: "run-${UUID.randomUUID()}"
        val plan = ChatMessageDispatchPlanner.plan(
            state = state,
            prompt = prompt,
            pendingImages = pendingImages,
            pendingFileReferences = pendingFileReferences,
            editBoundary = editBoundary,
            preserveCurrentDraft = preserveCurrentDraft,
            selectedSkillIds = selectedSkillIds,
            runId = runId,
            messageId = messageId,
        )
        val fileReferences = plan.fileReferences
        val currentTitle = readConversationTitle(conversationId)
        val ownedFallback = ownedAutoTitleFallback(conversationId)
        if (editBoundary != null) cancelAutoTitleJob(conversationId)
        val nextAutoTitle = uniqueConversationTitle(defaultConversationTitle(prompt, fileReferences), conversationId)
        val title = if (
            editBoundary?.userMessageIndex == 0 &&
            (currentTitle.isNullOrBlank() || (ownedFallback != null && currentTitle == ownedFallback))
        ) {
            nextAutoTitle
        } else {
            currentTitle?.takeIf(String::isNotBlank) ?: nextAutoTitle
        }

        putConversationTitle(conversationId, title)
        if (!state.hasEarlierMessages && state.roleplay == null && state.workflowMode in setOf(WorkflowMode.CHAT, WorkflowMode.SIMPLE) &&
            ((ownedFallback != null && currentTitle == ownedFallback) ||
                (currentTitle.isNullOrBlank() && state.messages.isEmpty()))
        ) {
            recordAutoTitleFallback(conversationId, title)
        }
        if (readSelectedConversationId() == conversationId) {
            setPaneSelectedConversationId(conversationId)
        }
        return launchRun(
            ComposerLaunchRequest(
                conversationId = conversationId,
                runId = runId,
                prompt = plan.runtimePrompt,
                images = pendingImages,
                history = plan.history,
                userHistoryMessage = plan.userHistoryMessage,
                messages = plan.messages,
                state = plan.nextState,
                reasoningEffort = state.reasoningEffort,
                selectedSkillIds = plan.selectedSkillIds,
                promptOptimizationSource = prompt,
                previousOptimizedPrompt = plan.previousOptimizedPrompt,
                promptOptimizationFileReferences = fileReferences,
                sourcePluginIds = sourcePluginIds + editBoundary?.sourcePluginIds.orEmpty(),
                sourcePluginRequestIds = sourcePluginRequestIds + editBoundary?.sourcePluginRequestIds.orEmpty(),
            ),
        )
    }

    fun submitChatSupplement(conversationId: String?, item: QueuedMessageUi) {
        val id = conversationId ?: return
        val runId = activeRunIdForConversation(id) ?: return
        if (!AgentMessageQueueReducer.canSupplement(item) || isRunStopRequested(runId)) return
        submissionDelivery.submit(id, runId, item.id) {
            gateway.sendSupplement(runId, item.content, item.id, item.sourcePluginIds, item.sourcePluginRequestIds)
        }
    }

    fun removeAcceptedSupplement(conversationId: String, queueId: String) {
        val state = readConversation(conversationId) ?: return
        val next = AgentMessageQueueReducer.remove(state, queueId)
        if (next !== state) {
            updateConversation(conversationId, next, false)
            persistConversations()
        }
    }

    fun settleSupplementReceipt(runId: String, queueId: String) =
        submissionDelivery.received(runId, queueId, conversationIdForRun)

    suspend fun finishSubmissionDelivery(runId: String): String? = submissionDelivery.finish(runId)

    private fun publishCurrentState() {
        _state.value = buildUiState(readSelectedConversationId(), readHomeState())
    }

    private fun buildUiState(conversationId: String?, active: AgentChatHomeUiState): ComposerDraftUiState =
        ComposerDraftUiState(
            conversationId = conversationId,
            inputText = active.input,
            inputSyncVersion = active.inputSyncVersion,
            pendingImages = active.pendingImages,
            pendingFileReferences = active.pendingFileReferences,
            queuedMessages = active.queuedMessages,
            messageEdit = active.messageEdit,
            hasPendingQueueCommit = pendingQueueCommits.isNotEmpty(),
        )
}
