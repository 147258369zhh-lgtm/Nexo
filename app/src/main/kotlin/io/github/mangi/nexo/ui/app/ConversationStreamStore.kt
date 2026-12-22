package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.application.conversation.waitingForApproval
import androidx.compose.runtime.snapshots.Snapshot
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AutomaticTitleGenerator
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunSettlementPolicy
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.workflow.OwnerGoalEdit
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.application.conversation.ManualRetryReview
import io.github.mangi.nexo.application.conversation.RetryReview
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.QueuedMessageUi
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ConversationStreamUiState(
    val activeRunIds: Set<String> = emptySet(),
    val streamingConversationIds: Set<String> = emptySet(),
    val compactingConversationIds: Set<String> = emptySet(),
    val pendingDeleteIds: Set<String> = emptySet(),
    val pendingGoalEditIds: Set<String> = emptySet(),
    val runtimeRecoveryInProgress: Boolean = false,
)

/**
 * Narrow StateFlow store owning active run subscriptions, streaming event projection & delta
 * flushing, run settlement, auto-title generation, message edit/delete/regenerate/compact actions,
 * and workflow goal persistence.
 */
internal class ConversationStreamStore(
    private val scope: CoroutineScope,
    private val defaultThinkingEnabled: Boolean,
    private val gateway: StreamRuntimeGateway,
    private val readSelectedConversationId: () -> String?,
    private val readHomeState: () -> AgentChatHomeUiState,
    private val readConversationsById: () -> Map<String, AgentChatHomeUiState>,
    private val readConversationTitle: (String) -> String?,
    private val isModelPickerChanging: () -> Boolean,
    private val updateCurrentConversation: (AgentChatHomeUiState, Boolean) -> Unit,
    private val updateConversation: (String, AgentChatHomeUiState, Boolean) -> Unit,
    private val putConversationTitle: (String, String) -> Unit,
    private val uniqueConversationTitle: (String, String, Int) -> String,
    private val persistConversations: ((() -> Unit)?) -> Deferred<Boolean>,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val runMessageProjector = AgentRunMessageProjector()
    val runStore: AgentRunStore = AgentRunStore(scope) { runId, event -> applyRunEvent(runId, event) }
    val pendingConversationDeletes = mutableSetOf<String>()
    val pendingGoalEdits = mutableSetOf<String>()
    // Never infer ownership from title text: an imported or manually entered title can equal a fallback.
    val autoTitleFallbacks = mutableMapOf<String, String>()
    val autoTitleJobs = mutableMapOf<String, Job>()
    val runtimeRecoveryInProgress = AtomicBoolean(false)

    private val _state = MutableStateFlow(ConversationStreamUiState())
    private data class PendingRevision(val runId: String, val messageId: String, val edit: Boolean)
    private val pendingRevisions = mutableMapOf<String, PendingRevision>()
    val state: StateFlow<ConversationStreamUiState> = _state.asStateFlow()

    // Collaborator ports wired by AgentAppState.
    internal var onLaunchRun: (RunLaunchParams) -> Boolean = { false }
    internal var onConfirmOptimizedPrompt: (String, String) -> Boolean = { _, _ -> false }
    internal var onSettleSupplementReceipt: (String, String) -> Unit = { _, _ -> }
    internal var onFinishSubmissionDelivery: suspend (String) -> String? = { null }
    internal var onDispatchQueuedMessage: (String, QueuedMessageUi) -> Unit = { _, _ -> }
    internal var onDeleteSettledConversation: (String) -> Unit = {}
    internal var onAbortPendingConversationDelete: (String) -> Unit = {}
    internal var onRemoveEmptiedConversation: (String) -> Unit = {}
    internal var onSummariesChanged: () -> Unit = {}
    internal var onPendingDeletesChanged: () -> Unit = {}

    fun publishStreamState() {
        val conversations = readConversationsById()
        _state.value = ConversationStreamUiState(
            activeRunIds = runStore.observedRunIds,
            streamingConversationIds = conversations.filterValues { it.isStreaming }.keys,
            compactingConversationIds = conversations.filterValues { it.isCompacting }.keys,
            pendingDeleteIds = pendingConversationDeletes.toSet(),
            pendingGoalEditIds = pendingGoalEdits.toSet(),
            runtimeRecoveryInProgress = runtimeRecoveryInProgress.get(),
        )
    }

    fun setRuntimeRecoveryInProgress(inProgress: Boolean) {
        runtimeRecoveryInProgress.set(inProgress)
        publishStreamState()
    }

    fun tryStartRuntimeRecovery(): Boolean {
        if (!runtimeRecoveryInProgress.compareAndSet(false, true)) return false
        publishStreamState()
        return true
    }

    fun addPendingDelete(conversationId: String) {
        pendingConversationDeletes.add(conversationId)
        publishStreamState()
        onPendingDeletesChanged()
    }

    fun removePendingDelete(conversationId: String): Boolean {
        val removed = pendingConversationDeletes.remove(conversationId)
        if (removed) {
            publishStreamState()
            onPendingDeletesChanged()
        }
        return removed
    }

    fun hasPendingDeletes(): Boolean = pendingConversationDeletes.isNotEmpty()

    fun isConversationBusy(id: String): Boolean = runStore.activeRunId(id) != null ||
        readConversationsById()[id]?.let { it.isStreaming || it.isCompacting || it.messageEdit != null } == true

    fun hasActiveOrStreamingRuns(): Boolean =
        runStore.hasActiveRuns || readConversationsById().values.any { it.isStreaming }

    fun conversationIdForRun(runId: String): String? = runStore.conversationId(runId)

    fun conversationStateForRun(runId: String): AgentChatHomeUiState {
        val conversationId = conversationIdForRun(runId) ?: return emptyChatState(defaultThinkingEnabled)
        return readConversationsById()[conversationId] ?: emptyChatState(defaultThinkingEnabled)
    }

    fun stopCurrentRun() {
        val runId = runStore.activeRunId(readSelectedConversationId()) ?: return
        stopRun(runId)
    }

    fun currentRunPhase(): io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunPhase? =
        runStore.runPhase(readSelectedConversationId())

    fun setCurrentRunPaused(paused: Boolean) {
        val runId = runStore.activeRunId(readSelectedConversationId()) ?: return
        scope.launch(ioDispatcher) {
            val accepted = gateway.controlRun(runId, if (paused) "pause" else "resume")
            if (!accepted) return@launch
            withContext(Dispatchers.Main.immediate) {
                runStore.updateRunPhases(listOf(
                    AgentRuntimeWire.ActiveRunSnapshot(
                        runId = runId,
                        conversationId = runStore.conversationId(runId).orEmpty(),
                        phase = if (paused) AgentRuntimeWire.RunPhase.Paused else AgentRuntimeWire.RunPhase.Running,
                    ),
                ))
                publishStreamState()
            }
        }
    }

    fun stopRun(runId: String) {
        conversationIdForRun(runId)?.let { id ->
            readConversationsById()[id]?.let { state ->
                val cleared = AgentMessageQueueReducer.clearInterruptFlags(state)
                if (cleared !== state) {
                    updateConversation(id, cleared, false)
                    persistConversations(null)
                }
            }
        }
        requestCancelRun(runId, byUser = true)
    }

    fun requestCancelRun(runId: String, byUser: Boolean = false) {
        if (!runStore.requestStop(runId, byUser)) return
        scope.launch(ioDispatcher) { gateway.cancelRun(runId) }
    }

    fun isReplyRewrite(runId: String): Boolean =
        readConversationsById()[conversationIdForRun(runId)]?.roleplayMessages?.pendingRewrites?.containsKey(runId) == true

    fun restoreRunEvents(runId: String, events: List<AgentEvent>) {
        if (isReplyRewrite(runId)) return
        Snapshot.withMutableSnapshot {
            flushPendingRunDelta(runId)
            if (events.any(ChatPromptDispatch::acknowledgesPrompt)) {
                conversationIdForRun(runId)?.let { onConfirmOptimizedPrompt(it, runId) }
            }
            val projection = runMessageProjector.replay(runId, events, conversationStateForRun(runId).messages)
            events.filterIsInstance<AgentEvent.UserSupplementReceived>().forEach { receipt ->
                receipt.queueId?.let { onSettleSupplementReceipt(runId, it) }
            }
            updateMessages(runId, updateTimestamp = projection.updateTimestamp) { projection.messages }
            events.filterIsInstance<AgentEvent.GuiControlChanged>().lastOrNull()?.let {
                runStore.updateGuiStatus(runId, it.status)
            }
            if (runStore.isStopRequested(runId) && events.any { it is AgentEvent.RunStarted }) {
                scope.launch(ioDispatcher) { gateway.cancelRun(runId) }
            }
            onSummariesChanged()
        }
    }

    fun enqueueRunEvent(runId: String, event: AgentEvent) {
        runStore.enqueue(runId, event)
    }

    fun flushPendingRunDelta(runId: String) {
        runStore.flush(runId)
    }

    fun applyRunEvent(runId: String, event: AgentEvent, persistSupplement: Boolean = true) {
        if (isReplyRewrite(runId)) {
            if (event is AgentEvent.RunStarted && runStore.isStopRequested(runId)) {
                scope.launch(ioDispatcher) { gateway.cancelRun(runId) }
            }
            return
        }
        if (ChatPromptDispatch.acknowledgesPrompt(event)) {
            conversationIdForRun(runId)?.let {
                if (onConfirmOptimizedPrompt(it, runId)) persistConversations(null)
            }
        }
        when (event) {
            is AgentEvent.GuiControlChanged -> {
                runStore.updateGuiStatus(runId, event.status)
                onSummariesChanged()
            }
            is AgentEvent.UserSupplementReceived -> {
                event.queueId?.let { onSettleSupplementReceipt(runId, it) }
                insertSupplementMessage(runId, event.index, event.text, persist = persistSupplement)
            }
            is AgentEvent.RunStarted -> if (runStore.isStopRequested(runId)) {
                scope.launch(ioDispatcher) { gateway.cancelRun(runId) }
            }
            is AgentEvent.AssistantBlockDelta,
            is AgentEvent.SubagentProgress,
            -> updateMessages(runId, updateTimestamp = false) { messages ->
                runMessageProjector.applyEvent(runId, event, messages)
            }
            else -> updateRunTrace(runId) { messages -> runMessageProjector.applyEvent(runId, event, messages) }
        }
    }

    fun invalidateAutoTitle(conversationId: String) {
        autoTitleFallbacks.remove(conversationId)
        autoTitleJobs.remove(conversationId)?.cancel()
    }

    fun clearAutoTitles() {
        autoTitleJobs.values.toList().forEach(Job::cancel)
        autoTitleJobs.clear()
        autoTitleFallbacks.clear()
    }

    fun cancelAutoTitleJob(conversationId: String) {
        autoTitleJobs.remove(conversationId)?.cancel()
    }

    fun recordAutoTitleFallback(conversationId: String, title: String) {
        autoTitleFallbacks[conversationId] = title
    }

    fun ownedAutoTitleFallback(conversationId: String): String? = autoTitleFallbacks[conversationId]

    fun scheduleAutoTitle(conversationId: String, input: AgentAppState.ChatTitleInput, reply: String) {
        if (autoTitleFallbacks[conversationId] != input.expected || readConversationTitle(conversationId) != input.expected) return
        autoTitleFallbacks.remove(conversationId) // One attempt, even if the model gives no valid title.
        val config = input.config ?: return
        if (input.prompt.isBlank()) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val generated = gateway.generateAutoTitle(config, input.prompt, reply, input.onDeviceOnly) ?: return@launch
                if (conversationId !in readConversationsById() || conversationId in pendingConversationDeletes ||
                    gateway.isBackupOperationActive() || readConversationTitle(conversationId) != input.expected
                ) return@launch
                val title = uniqueConversationTitle(generated, conversationId, AutomaticTitleGenerator.MAX_TITLE_CHARS)
                if (title == input.expected) return@launch
                putConversationTitle(conversationId, title)
                onSummariesChanged()
                if (!persistConversations(null).await() && readConversationTitle(conversationId) == title) {
                    putConversationTitle(conversationId, input.expected)
                    onSummariesChanged()
                    persistConversations(null)
                }
            } finally {
                if (autoTitleJobs[conversationId] === coroutineContext[Job]) autoTitleJobs.remove(conversationId)
            }
        }
        autoTitleJobs[conversationId] = job
        job.start()
    }

    fun applyRunResult(
        runId: String,
        result: AgentRuntimeWire.RunResult,
        acknowledgeRuntimeResult: Boolean = false,
        autoTitle: AgentAppState.ChatTitleInput? = null,
        failedBeforeDispatch: Boolean = false,
    ) {
        flushPendingRunDelta(runId)
        val completedConversationId = conversationIdForRun(runId) ?: return
        if (!runStore.beginSettlement(runId)) return
        if (failedBeforeDispatch && !result.ok && result.runId == runId && result.operation == AgentRuntimeWire.OP_CHAT) {
            neverDispatched[completedConversationId] = runId
            if (neverDispatched.size > 64) neverDispatched.remove(neverDispatched.keys.first())
        } else {
            neverDispatched.remove(completedConversationId)
        }
        if (result.ok) onConfirmOptimizedPrompt(completedConversationId, runId)
        val explicitlyStoppedByUser = runStore.wasStoppedByUser(runId)
        val rewriting = result.operation == AgentRuntimeWire.OP_REWRITE_REPLY || isReplyRewrite(runId)
        if (rewriting) {
            val conversationId = conversationIdForRun(runId)
            val existing = conversationId?.let { readConversationsById()[it] }
            if (conversationId != null && existing != null && result.contextSnapshotRef.isBlank()) {
                updateConversation(conversationId, RoleplayConversationReducer.applyRewrite(existing, runId, result).copy(isStreaming = true), true)
            }
            runMessageProjector.clearRun(runId)
            onSummariesChanged()
            persistRunResult(runId, completedConversationId, result, acknowledgeRuntimeResult, explicitlyStoppedByUser, resumeQueue = false)
            return
        }
        updateRunTrace(runId) { messages ->
            runMessageProjector.finishContextCompaction(
                runId,
                runMessageProjector.finalizeRun(runId, messages),
                if (result.ok) "上下文压缩完成" else result.error ?: "上下文压缩已停止",
            )
        }
        if (result.contextSnapshotRef.isBlank()) {
            val effectiveTranscript = if (
                result.transcript.isEmpty() &&
                result.operation != AgentRuntimeWire.OP_COMPACT
            ) {
                synthesizeFallbackTranscript(completedConversationId, runId, result)
            } else {
                result.transcript
            }
            applyConversationHistoryResult(
                runId, effectiveTranscript, result.contextSnapshot, !result.ok || result.contextSnapshot != null, result.onDeviceOnly,
            )
        }
        when {
            result.waitingForApproval -> updateMessages(runId) { messages ->
                AgentRunMessageProjector.applyApproval(runId, messages, result)
            }
            result.operation == AgentRuntimeWire.OP_COMPACT ||
                readConversationsById()[conversationIdForRun(runId)]?.isCompacting == true -> updateMessages(runId) { messages ->
                AgentRunMessageProjector.mergeCompactionResultNotice(
                    runId = runId,
                    messages = messages,
                    ok = result.ok,
                    detail = if (result.ok) "上下文压缩完成" else result.error ?: "上下文压缩失败",
                )
            }
            else -> {
                val userContent = AgentPendingResultRecovery.resultDisplayContent(result)
                val notice = when {
                    result.ok && userContent.isNotBlank() -> null
                    result.ok -> SystemNoticeCode.EmptyResult
                    result.error == LEGACY_STOPPED_ERROR || result.error == SYNTHETIC_STATUS_STOPPED -> SystemNoticeCode.Stopped
                    else -> SystemNoticeCode.RuntimeFailed
                }
                updateMessages(runId) { messages ->
                    AgentRunMessageProjector.applyDirectMediaArtifacts(
                        runId, result,
                        AgentRunMessageProjector.applyResult(
                            runId, messages, userContent, notice,
                            detail = result.error.takeIf { notice == SystemNoticeCode.RuntimeFailed },
                        ),
                    )
                }
            }
        }
        conversationIdForRun(runId)?.let { id ->
            readConversationsById()[id]?.let { updateConversation(id, RoleplayConversationReducer.linkRun(it, runId), true) }
        }
        runMessageProjector.clearRun(runId)
        onSummariesChanged()
        persistRunResult(runId, completedConversationId, result, acknowledgeRuntimeResult, explicitlyStoppedByUser, resumeQueue = true, autoTitle = autoTitle)
    }

    private fun persistRunResult(
        runId: String,
        conversationId: String,
        result: AgentRuntimeWire.RunResult,
        acknowledgeRuntimeResult: Boolean,
        explicitlyStoppedByUser: Boolean,
        resumeQueue: Boolean,
        autoTitle: AgentAppState.ChatTitleInput? = null,
    ) {
        var acknowledged = !acknowledgeRuntimeResult
        val saved = persistConversations(
            if (acknowledgeRuntimeResult && result.contextSnapshotRef.isBlank()) {
                { acknowledged = gateway.ackResult(runId) }
            } else null,
        )
        scope.launch {
            val resultSaved = saved.await() && result.contextSnapshotRef.isBlank()
            val unconfirmedQueueId = onFinishSubmissionDelivery(runId)
            val stoppedDuringSettlement = runStore.wasStoppedByUser(runId)
            setConversationStreaming(runId, false)
            runStore.remove(runId)
            publishStreamState()
            onSummariesChanged()
            val decision = AgentRunSettlementPolicy.decide(
                pendingDelete = conversationId in pendingConversationDeletes,
                resultSaved = resultSaved,
                acknowledged = acknowledged,
                resumeQueue = resumeQueue,
                pendingGoalEdit = conversationId in pendingGoalEdits,
                activeRunExists = runStore.activeRunId(conversationId) != null,
                autoTitleRequested = autoTitle != null,
                chatOperation = result.operation == AgentRuntimeWire.OP_CHAT,
                resultOk = result.ok,
                resultPaused = result.pause != null || result.waitingForApproval,
                resultContentNonBlank = result.content.isNotBlank(),
                explicitlyStoppedByUser = explicitlyStoppedByUser,
                stoppedDuringSettlement = stoppedDuringSettlement,
                stoppedResultError = !result.ok &&
                    (result.error == LEGACY_STOPPED_ERROR || result.error == SYNTHETIC_STATUS_STOPPED),
            )
            when (decision.pendingDeleteResolution) {
                AgentRunSettlementPolicy.PendingDeleteResolution.COMMIT -> {
                    pendingRevisions.remove(conversationId)
                    onDeleteSettledConversation(conversationId)
                    return@launch
                }
                AgentRunSettlementPolicy.PendingDeleteResolution.ABORT -> {
                    pendingRevisions.remove(conversationId)
                    onAbortPendingConversationDelete(conversationId)
                    return@launch
                }
                AgentRunSettlementPolicy.PendingDeleteResolution.NONE -> Unit
            }
            val revision = pendingRevisions.remove(conversationId)
            if (revision != null && revision.runId == runId) {
                if (resultSaved && acknowledged && runStore.activeRunId(conversationId) == null) {
                    if (revision.edit) {
                        if (readSelectedConversationId() == conversationId) beginMessageEdit(revision.messageId)
                    } else {
                        deleteMessageTurn(conversationId, revision.messageId)
                    }
                } else {
                    gateway.showToastRes(R.string.conversation_persistence_failed, long = true)
                }
                return@launch
            }
            if (!decision.mayContinue) return@launch
            if (decision.shouldScheduleAutoTitle) {
                autoTitle?.let { scheduleAutoTitle(conversationId, it, result.content) }
            }
            val finishedState = readConversationsById()[conversationId]
            if (finishedState != null) {
                when (AgentRunSettlementPolicy.queueAction(
                    hasQueuedMessages = finishedState.queuedMessages.isNotEmpty(),
                    hasUnconfirmedQueueMessage = finishedState.queuedMessages.any { it.id == unconfirmedQueueId },
                )) {
                    AgentRunSettlementPolicy.QueueAction.NONE -> Unit
                    AgentRunSettlementPolicy.QueueAction.BLOCKED_BY_UNCONFIRMED_RECEIPT -> return@launch
                    AgentRunSettlementPolicy.QueueAction.ADVANCE -> {
                        val (queueState, nextQueued) = AgentMessageQueueReducer.nextToSendAfterRun(
                            state = finishedState,
                            stoppedByUser = decision.stoppedByUser,
                        )
                        if (nextQueued != null) {
                            onDispatchQueuedMessage(conversationId, nextQueued)
                        } else if (queueState !== finishedState) {
                            updateConversation(conversationId, queueState, false)
                            persistConversations(null)
                        }
                    }
                }
            }
        }
    }

    fun updateRunTrace(runId: String, transform: (List<AgentChatMessageUi>) -> List<AgentChatMessageUi>) {
        if (updateMessages(runId, transform = transform)) onSummariesChanged()
    }

    fun insertSupplementMessage(runId: String, index: Int, text: String, persist: Boolean = true) {
        updateMessages(runId) { messages ->
            AgentPendingResultRecovery.mergeSupplements(
                runId = runId,
                supplements = listOf(
                    io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload.Supplement(
                        index = index,
                        text = text,
                        createdAt = System.currentTimeMillis(),
                    ),
                ),
                messages = messages,
            )
        }
        onSummariesChanged()
        if (persist) persistConversations(null)
    }

    fun updateMessages(
        runId: String,
        updateTimestamp: Boolean = true,
        transform: (List<AgentChatMessageUi>) -> List<AgentChatMessageUi>,
    ): Boolean {
        val conversationId = conversationIdForRun(runId) ?: return false
        val state = readConversationsById()[conversationId] ?: return false
        val messages = transform(state.messages)
        if (messages === state.messages) return false
        updateConversation(conversationId, state.copy(messages = messages), updateTimestamp)
        return true
    }

    private fun synthesizeFallbackTranscript(
        conversationId: String,
        runId: String,
        result: AgentRuntimeWire.RunResult,
    ): List<ConversationMessage> {
        val state = readConversationsById()[conversationId] ?: return emptyList()
        val streamedText = state.messages
            .filterIsInstance<io.github.mangi.nexo.ui.model.AgentMessageUi>()
            .filter { msg ->
                msg.id == runId ||
                    msg.id == "agent-$runId" ||
                    msg.id == "assistant-$runId" ||
                    msg.id.startsWith("$runId-") ||
                    msg.id.startsWith("agent-$runId-") ||
                    msg.id.startsWith("assistant-$runId-")
            }
            .joinToString("\n") { it.content.trim() }
            .trim()
        val displayContent = streamedText.ifBlank {
            AgentPendingResultRecovery.resultDisplayContent(result).trim()
        }
        if (displayContent.isBlank()) return emptyList()
        return listOf(
            ConversationMessage(
                role = "assistant",
                content = displayContent,
                messageId = "assistant-$runId",
                historyRunId = runId,
                onDeviceOnly = result.onDeviceOnly,
            ),
        )
    }

    fun applyConversationHistoryResult(
        runId: String,
        additions: List<ConversationMessage>,
        snapshot: io.github.mangi.nexo.agent.model.AgentContextSnapshot? = null,
        retainPendingSupplements: Boolean = snapshot != null,
        onDeviceOnly: Boolean? = null,
    ) {
        val conversationId = conversationIdForRun(runId) ?: return
        val state = readConversationsById()[conversationId] ?: return
        val outcome = AgentRuntimeHistoryReducer.apply(state, runId, additions, snapshot, retainPendingSupplements, onDeviceOnly)
        if (!outcome.alreadyApplied) updateConversation(conversationId, outcome.state, true)
    }

    fun setConversationStreaming(runId: String, isStreaming: Boolean) {
        val conversationId = conversationIdForRun(runId) ?: return
        val state = readConversationsById()[conversationId] ?: return
        updateConversation(conversationId, state.copy(isStreaming = isStreaming, isCompacting = state.isCompacting && isStreaming), true)
        if (isStreaming) {
            scope.launch(ioDispatcher) {
                val active = runStore.activeRunId(conversationId) ?: return@launch
                val query = gateway.queryActiveRuns()
                if (query is io.github.mangi.nexo.agent.runtime.AgentRuntimeClient.ActiveRunsQuery.Known) {
                    withContext(Dispatchers.Main.immediate) {
                        runStore.updateRunPhases(query.runs)
                        publishStreamState()
                    }
                }
            }
        }
        publishStreamState()
    }

    fun selectReplyCandidate(messageId: String, index: Int) {
        val homeState = readHomeState()
        if (homeState.isStreaming || homeState.messageEdit != null) return
        val updated = RoleplayConversationReducer.select(homeState, messageId, index) ?: return
        updateCurrentConversation(updated, true)
        onSummariesChanged()
        persistConversations(null)
    }

    fun beginMessageEdit(messageId: String) {
        val homeState = readHomeState()
        if (homeState.messageEdit != null) return
        val conversationId = readSelectedConversationId() ?: return
        if (deferRevisionIfRunning(conversationId, homeState, messageId, edit = true)) return
        if (homeState.roleplay != null) {
            val next = ConversationMessageRevisionBuilder.buildRoleplayEditState(homeState, messageId) ?: return
            updateCurrentConversation(next, true)
            return
        }
        val boundary = revisionBoundary(messageId) ?: return
        updateCurrentConversation(ConversationMessageRevisionBuilder.buildStandardEditState(homeState, boundary), true)
        if (boundary.contextWasCompacted) {
            gateway.showToastRes(R.string.state_ui_the_earlier_context_has_been_compressed_and_will_cf6c86, long = true)
        }
    }

    fun cancelMessageEdit() {
        val homeState = readHomeState()
        val edit = homeState.messageEdit ?: return
        updateCurrentConversation(
            homeState.copy(
                input = edit.previousInput, pendingImages = edit.previousImages,
                pendingFileReferences = edit.previousFileReferences, messageEdit = null,
            ),
            true,
        )
    }

    fun messageRevisionImpact(messageId: String): MessageRevisionImpact? {
        val homeState = readHomeState()
        return if (homeState.roleplay != null && messageId.startsWith("greeting-")) MessageRevisionImpact(0)
        else revisionBoundary(messageId)?.let { MessageRevisionImpact(laterTurnCount = it.laterTurnCount) }
    }

    private fun revisionBoundary(messageId: String): AgentConversationRevisionReducer.Boundary? {
        val homeState = readHomeState()
        return AgentConversationRevisionReducer.boundary(homeState, messageId).also { boundary ->
            if (boundary == null && homeState.hasEarlierMessages) {
                gateway.showToastRes(R.string.conversation_load_turn_start, long = false)
            }
        }
    }

    fun deleteMessageTurn(messageId: String) {
        val conversationId = readSelectedConversationId() ?: return
        deleteMessageTurn(conversationId, messageId)
    }

    private fun deferRevisionIfRunning(
        conversationId: String, state: AgentChatHomeUiState, messageId: String, edit: Boolean,
    ): Boolean {
        val runId = runStore.activeRunId(conversationId)
        if (runId == null && !state.isStreaming && !state.isCompacting) return false
        if (runId != null && conversationId !in pendingConversationDeletes &&
            state.messages.any { it.id == messageId } && conversationId !in pendingRevisions
        ) {
            pendingRevisions[conversationId] = PendingRevision(runId, messageId, edit)
            stopRun(runId)
        }
        return true
    }

    private fun deleteMessageTurn(conversationId: String, messageId: String) {
        val homeState = readConversationsById()[conversationId] ?: return
        if (homeState.messageEdit != null) return
        if (deferRevisionIfRunning(conversationId, homeState, messageId, edit = false)) return
        if (homeState.roleplay != null && messageId.startsWith("greeting-")) {
            val updated = ConversationMessageRevisionBuilder.buildGreetingDeleteState(homeState, messageId) ?: return
            updateConversation(conversationId, updated, true)
            onSummariesChanged()
            persistConversations(null)
            return
        }
        if (AgentConversationRevisionReducer.boundary(homeState, messageId) == null) return
        val removed = AgentConversationRevisionReducer.deleteFromTurn(homeState, messageId) ?: return
        invalidateAutoTitle(conversationId)
        val removedIds = homeState.messages.mapTo(mutableSetOf()) { it.id }.apply {
            removeAll(removed.messages.map { it.id }.toSet())
        }
        val revised = if (removed.roleplay == null) removed else removed.copy(
            roleplayMessages = removed.roleplayMessages.copy(
                links = removed.roleplayMessages.links.filterKeys { it !in removedIds },
                revisions = removed.roleplayMessages.revisions.filterKeys { it !in removedIds },
            ),
        )
        if (revised.messages.isEmpty() && !revised.hasEarlierMessages) {
            onRemoveEmptiedConversation(conversationId)
            return
        }
        updateConversation(conversationId, revised, true)
        onSummariesChanged()
        persistConversations(null)
    }

    private val retryChecks = mutableSetOf<String>()
    // Local evidence only. A restored or imported conversation must present a matching execution ledger.
    private val neverDispatched = linkedMapOf<String, String>()

    suspend fun retryFailedMessage(messageId: String): RetryReview? {
        val conversationId = readSelectedConversationId() ?: return RetryReview.CHANGED
        val current = readHomeState()
        if (current.isStreaming || current.isCompacting || current.messageEdit != null || !current.isConversationLoaded ||
            runStore.activeRunId(conversationId) != null || conversationId in pendingConversationDeletes ||
            conversationId in pendingGoalEdits || isModelPickerChanging() || conversationId.isReadOnlyExternalArchiveConversation()
        ) return RetryReview.CHANGED
        val notice = current.messages.lastOrNull() as? SystemNoticeMessageUi ?: return RetryReview.CHANGED
        if (notice.id != messageId || !ManualRetryReview.retryable(notice.code)) return RetryReview.CHANGED
        val boundary = revisionBoundary(messageId) ?: return RetryReview.UNKNOWN
        if (boundary.laterTurnCount != 0 || boundary.contextWasCompacted) return RetryReview.UNKNOWN
        val user = current.journal.ifEmpty { current.history }.lastOrNull {
            it.role == "user" && !it.contextSummary && it.messageId == boundary.userMessage.id
        } ?: return RetryReview.UNKNOWN
        val original = user.historyRunId
        if (original.isBlank() || !(messageId == "interrupted-$original" || messageId == "assistant-$original" ||
                messageId.startsWith("assistant-$original-")) || user.messageId.startsWith("user-$original-supplement-")
        ) return RetryReview.UNKNOWN
        if (!retryChecks.add(conversationId)) return RetryReview.CHANGED
        try {
            if (neverDispatched[conversationId] != original) gateway.reviewRetry(conversationId, original, notice.code)?.let { return it }
            if (readSelectedConversationId() != conversationId || current !== readHomeState() ||
                runStore.activeRunId(conversationId) != null || conversationId in pendingConversationDeletes ||
                conversationId in pendingGoalEdits || isModelPickerChanging()
            ) return RetryReview.CHANGED
            val retry = ConversationMessageRevisionBuilder.buildStandardRegenerateParams(conversationId, current, boundary)
            val files = io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec.parse(boundary.userMessage.content)
            val params = retry.copy(
                inheritedOnDeviceOnly = user.onDeviceOnly == true,
                promptOptimizationFileReferences = files.references,
                promptOptimizationSource = files.request,
                previousOptimizedPrompt = boundary.userMessage.sentOptimizedPrompt,
            )
            if (!onLaunchRun(params)) return RetryReview.CHANGED
            neverDispatched.remove(conversationId, original)
            return null
        } finally {
            retryChecks.remove(conversationId)
        }
    }

    fun regenerateMessage(messageId: String) {
        val homeState = readHomeState()
        if (homeState.isStreaming || homeState.messageEdit != null) return
        if (homeState.messages.any { it.id == messageId && it is SystemNoticeMessageUi }) return
        val conversationId = readSelectedConversationId() ?: return
        if (homeState.roleplay != null) {
            val params = ConversationMessageRevisionBuilder.buildRoleplayRegenerateParams(conversationId, homeState, messageId) ?: return
            onLaunchRun(params)
            return
        }
        val boundary = revisionBoundary(messageId) ?: return
        if (boundary.userMessageIndex == 0) autoTitleJobs.remove(conversationId)?.cancel()
        if (boundary.contextWasCompacted) {
            gateway.showToastRes(R.string.state_ui_the_earlier_context_has_been_compressed_and_will_cf6c86, long = true)
        }
        onLaunchRun(ConversationMessageRevisionBuilder.buildStandardRegenerateParams(conversationId, homeState, boundary))
    }

    fun compactCurrentContext(selection: IntRange? = null, selections: List<IntRange> = emptyList()) {
        val conversationId = readSelectedConversationId() ?: return
        val homeState = readHomeState()
        if (runStore.activeRunId(conversationId) != null || !homeState.canCompactContext || isModelPickerChanging()) return
        onLaunchRun(
            RunLaunchParams(
                conversationId = conversationId,
                runId = UUID.randomUUID().toString(),
                prompt = "",
                images = emptyList(),
                history = homeState.history,
                userHistoryMessage = null,
                messages = homeState.messages,
                state = homeState,
                reasoningEffort = homeState.reasoningEffort,
                operation = AgentRuntimeWire.OP_COMPACT,
                compactionSelection = selection,
                compactionSelections = selections,
            ),
        )
    }

    suspend fun saveWorkflowGoal(conversationId: String, edit: OwnerGoalEdit) {
        check(readSelectedConversationId() == conversationId) { "GOAL_EDIT_CONFLICT" }
        val runId = runStore.activeRunId(conversationId)
        check(conversationId !in pendingConversationDeletes && (runId != null || !readHomeState().isStreaming)) {
            "GOAL_EDIT_STILL_RUNNING"
        }
        check(pendingGoalEdits.add(conversationId)) { "GOAL_EDIT_STILL_RUNNING" }
        publishStreamState()
        try {
            gateway.saveOwnerGoal(conversationId, runId, edit)
        } finally {
            pendingGoalEdits.remove(conversationId)
            publishStreamState()
        }
    }
}
