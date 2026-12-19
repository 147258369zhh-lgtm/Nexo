package io.github.mangi.nexo.ui.app

import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.AgentContextRestore
import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.LongMessagePromptOptimization
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunCheckpoint
import io.github.mangi.nexo.agent.runtime.AgentRunCheckpointStore
import io.github.mangi.nexo.agent.runtime.AgentRunRecoveryCoordinator
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentRuntimeService
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RecoveredRunInputStore
import io.github.zhh_lgtm.nexo.run.input.RunInputForms
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.application.conversation.RoleplayConversationReducer
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.meeting.MeetingRunCoordinator
import io.github.mangi.nexo.ui.model.SystemNoticeCode
import io.github.mangi.nexo.ui.model.SystemNoticeMessageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.mangi.nexo.agent.runtime.ChatRunRecovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Narrow runtime recovery collaborator extracted from AgentAppState: reconciles checkpoints,
 * completed outbox runs, live run reattachment, and recovered user-input continuations.
 */
internal class ConversationRunRecoveryCoordinator(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val sessionStore: SessionBranchStore,
    private val streamStore: ConversationStreamStore,
    private val searchArchiveStore: ConversationSearchArchiveStore,
    private val runLauncher: ConversationRunLauncher,
    private val verdictFor: (String) -> ReplayVerdict,
) {
    fun startInitialRecovery() {
        streamStore.setRuntimeRecoveryInProgress(true)
        scope.launch(Dispatchers.IO) {
            try {
                recoverRuntimeRuns()
                searchArchiveStore.importArchivedExternalRuns()
                AgentRuntimeService.reconcileLedger(appContext)
                val pendingDispatch = RunUserInput.restore(appContext)
                pendingDispatch.forEach { (request, answer) ->
                    try {
                        resumeRecoveredRunInput(request, answer, retryPendingDispatch = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AndroidAgentLogger.warnThrottled("agent_pending_input_dispatch_failed") {
                            "Pending input dispatch failed: type=${failure.safeLogType()}"
                        }
                    }
                }
            } finally {
                streamStore.setRuntimeRecoveryInProgress(false)
            }
        }
    }

    fun refreshRuntimeResults() {
        if (!streamStore.tryStartRuntimeRecovery()) return
        scope.launch(Dispatchers.IO) {
            try {
                recoverRuntimeRuns()
                searchArchiveStore.importArchivedExternalRuns()
            } finally {
                streamStore.setRuntimeRecoveryInProgress(false)
            }
        }
    }

    /** 用 checkpoint、终态 outbox 与 active session 一次性对账，避免用进程存活推断 run 状态。 */
    suspend fun recoverRuntimeRuns() {
        val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
        val checkpoints = withContext(Dispatchers.IO) { AgentRunCheckpointStore.list(appContext, verdictFor) }
        val snapshot = ChatRunRecovery.snapshot(
            readResults = {
                val queries = listOf(AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, RuntimeDirectMediaActions.SOURCE)
                    .map(client::queryCompletedRuns)
                ChatRunRecovery.Results(
                    queries.filterIsInstance<AgentRuntimeClient.CompletedRunsQuery.Known>().flatMap { it.runs },
                    known = queries.all { it is AgentRuntimeClient.CompletedRunsQuery.Known },
                )
            },
            readActive = { client.queryActiveRuns() as? AgentRuntimeClient.ActiveRunsQuery.Known },
            stableRunId = { it.result.runId.ifBlank { it.handoff.id } },
            onInitialUnavailable = {
                AndroidAgentLogger.warnThrottled("agent_ui_drain_results_failed") {
                    "Agent UI pending result recovery failed"
                }
            },
        )
        val completedRuns = snapshot.completed
        val activeStateKnown = snapshot.active != null
        val terminalStateKnown = snapshot.terminalKnown
        val activeRunIds = snapshot.active?.runIds.orEmpty()
        val locallyObservedRunIds = withContext(Dispatchers.Main) { streamStore.runStore.observedRunIds }
        val plan = AgentRunRecoveryCoordinator.plan(
            checkpoints = checkpoints,
            completedRuns = completedRuns,
            activeStateKnown = activeStateKnown,
            terminalStateKnown = terminalStateKnown,
            activeRunIds = activeRunIds,
            locallyObservedRunIds = locallyObservedRunIds,
        )
        val knownRunIds = checkpoints.mapTo(mutableSetOf()) { it.runId }.apply {
            addAll(completedRuns.map { it.result.runId.ifBlank { it.handoff.id } })
            addAll(locallyObservedRunIds)
        }
        val preparingRuns = snapshot.active?.runs.orEmpty()
            .filter { it.handoffSource == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE && it.runId !in knownRunIds }
        val recoveringConversationIds = buildSet {
            plan.completed.forEach { AgentRunRecoveryCoordinator.owner(it.result.handoff)?.let { owner -> add(owner.conversationId) } }
            plan.interrupted.forEach { AgentRunRecoveryCoordinator.owner(it.handoff)?.let { owner -> add(owner.conversationId) } }
            plan.reattach.forEach { AgentRunRecoveryCoordinator.owner(it.handoff)?.let { owner -> add(owner.conversationId) } }
            preparingRuns.forEach { add(it.conversationId) }
        }
        sessionStore.withLoadedConversations(recoveringConversationIds) {
            val orphanRewrites = if (activeStateKnown && terminalStateKnown) withContext(Dispatchers.Main) {
                val observed = checkpoints.mapTo(mutableSetOf()) { it.runId }.apply {
                    addAll(completedRuns.map { it.result.runId })
                    addAll(activeRunIds)
                    addAll(streamStore.runStore.observedRunIds)
                }
                sessionStore.conversationsById.flatMap { (id, state) ->
                    state.roleplayMessages.pendingRewrites.keys.filterNot { it in observed }.map { id to it }
                }
            } else emptyList()
            if (plan.completed.isEmpty() && plan.interrupted.isEmpty() &&
                plan.reattach.isEmpty() && preparingRuns.isEmpty() && orphanRewrites.isEmpty()
            ) {
                return@withLoadedConversations
            }

            val acknowledgeAfterSave = mutableListOf<String>()
            val removeAfterSave = mutableListOf<String>()
            val changed = withContext(Dispatchers.Main) {
                var stateChanged = false
                plan.completed.forEach { recoveryPlan ->
                    val completedRun = recoveryPlan.result
                    val runId = completedRun.result.runId.ifBlank { completedRun.handoff.id }
                    val payload = AgentRunRecoveryCoordinator.owner(completedRun.handoff) ?: return@forEach
                    val conversationId = payload.conversationId
                    val state = sessionStore.conversationsById[conversationId]
                    if (state == null) {
                        acknowledgeAfterSave += runId
                        return@forEach
                    }
                    recoveryPlan.checkpoint?.let { checkpoint ->
                        stateChanged = restoreCheckpointTrace(checkpoint, interrupted = false) || stateChanged
                    }
                    val result = completedRun.result
                    if (result.ok) stateChanged = runLauncher.confirmOptimizedChatPrompt(conversationId, runId) || stateChanged
                    val recovery = AgentPendingResultRecovery.apply(
                        state = sessionStore.conversationsById[conversationId] ?: state,
                        runId = runId,
                        result = result,
                        handoffOnDeviceOnly = payload.onDeviceOnly,
                        promptSupplement = payload.promptSupplement,
                        supplements = payload.supplements,
                    )
                    if (recovery.alreadyApplied && recovery.state === sessionStore.conversationsById[conversationId]) {
                        acknowledgeAfterSave += runId
                        return@forEach
                    }
                    sessionStore.updateConversation(conversationId, recovery.state)
                    acknowledgeAfterSave += runId
                    stateChanged = true
                }

                plan.interrupted.forEach { checkpoint ->
                    removeAfterSave += checkpoint.runId
                    stateChanged = restoreCheckpointTrace(checkpoint, interrupted = true) || stateChanged
                }
                orphanRewrites.forEach { (conversationId, runId) ->
                    sessionStore.conversationsById[conversationId]?.let { state ->
                        sessionStore.updateConversation(
                            conversationId,
                            RoleplayConversationReducer.applyRewrite(
                                state, runId,
                                AgentRuntimeWire.RunResult(
                                    runId, false, "", "重新生成已中断，原回复已保留。",
                                    operation = AgentRuntimeWire.OP_REWRITE_REPLY,
                                ),
                            ),
                        )
                        stateChanged = true
                    }
                }
                if (stateChanged) searchArchiveStore.refreshConversationSummaries()
                stateChanged
            }

            ChatRunRecovery.settle(
                changed, acknowledgeAfterSave, removeAfterSave,
                save = { withContext(Dispatchers.Main) { sessionStore.persistConversations() }.await() },
                acknowledge = client::ackResult,
                remove = { AgentRunCheckpointStore.remove(appContext, it) },
            ) { acknowledged ->
                withContext(Dispatchers.Main) {
                    plan.completed.forEach { completed ->
                        val runId = completed.result.result.runId.ifBlank { completed.result.handoff.id }
                        val id = AgentRunRecoveryCoordinator.owner(completed.result.handoff)?.conversationId ?: return@forEach
                        if (id in streamStore.pendingConversationDeletes && streamStore.runStore.activeRunId(id) == null) {
                            if (runId in acknowledged) sessionStore.deleteSettledConversation(id)
                            else sessionStore.abortPendingConversationDelete(id)
                        }
                    }
                    plan.interrupted.forEach { checkpoint ->
                        val id = AgentRunRecoveryCoordinator.owner(checkpoint.handoff)?.conversationId ?: return@forEach
                        if (id in streamStore.pendingConversationDeletes && streamStore.runStore.activeRunId(id) == null) {
                            sessionStore.deleteSettledConversation(id)
                        }
                    }
                }
            }

            plan.reattach.forEach { checkpoint ->
                withContext(Dispatchers.Main) {
                    AgentRunRecoveryCoordinator.owner(checkpoint.handoff)?.let { owner ->
                        startReattachedRun(checkpoint.runId, owner.conversationId, checkpoint.operation, checkpoint.rewriteTargetMessageId)
                    }
                }
            }
            preparingRuns.forEach { run ->
                withContext(Dispatchers.Main) { startReattachedRun(run.runId, run.conversationId, run.operation) }
            }
        }
    }

    /** 把安全事件恢复为 UI 轨迹；半截回复不进入模型 history，设备工具也不会重放。 */
    private fun restoreCheckpointTrace(
        checkpoint: AgentRunCheckpoint,
        interrupted: Boolean,
    ): Boolean {
        val runId = checkpoint.runId
        if (runId.isBlank()) return false
        val owner = AgentRunRecoveryCoordinator.owner(checkpoint.handoff) ?: return false
        val conversationId = owner.conversationId
        val existing = sessionStore.conversationsById[conversationId] ?: return false
        if (AgentRuntimeHistoryReducer.wasApplied(existing, runId)) return false
        if (checkpoint.operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            val restored = RoleplayConversationReducer.restorePendingRewrite(existing, runId, checkpoint.rewriteTargetMessageId)
            if (interrupted) {
                sessionStore.updateConversation(
                    conversationId,
                    RoleplayConversationReducer.applyRewrite(
                        restored, runId,
                        AgentRuntimeWire.RunResult(
                            runId, false, "", "重新生成已中断，原回复已保留。",
                            operation = AgentRuntimeWire.OP_REWRITE_REPLY,
                            rewriteTargetMessageId = checkpoint.rewriteTargetMessageId,
                        ),
                    ),
                )
            } else {
                sessionStore.updateConversation(conversationId, restored)
            }
            return interrupted || restored != existing
        }

        if (!streamStore.runStore.register(runId, conversationId, observed = false)) return false
        sessionStore.updateConversation(
            conversationId,
            existing.copy(isStreaming = true, isCompacting = checkpoint.operation == AgentRuntimeWire.OP_COMPACT),
        )
        streamStore.restoreRunEvents(runId, checkpoint.events)
        streamStore.flushPendingRunDelta(runId)
        val projector = streamStore.runMessageProjector
        streamStore.updateRunTrace(runId) { messages ->
            val finalizedThinking = projector.finalizeThinking(runId, messages)
            val finalizedText = projector.finalizeText(runId, finalizedThinking)
            if (interrupted) {
                val interruptedTools = projector.interruptRunningTools(
                    reason = if (checkpoint.operation == AgentRuntimeWire.OP_DIRECT_MEDIA && checkpoint.events.any { it is AgentEvent.ToolStarted })
                        "媒体请求结果未确认，请先核对作品或原请求，不要重新提交。"
                    else appContext.getString(R.string.system_notice_interrupted),
                    messages = projector.finishContextCompaction(runId, finalizedText, "上下文压缩已中断"),
                )
                val noticeId = "interrupted-$runId"
                if (interruptedTools.any { it.id == noticeId }) interruptedTools
                else interruptedTools + SystemNoticeMessageUi(id = noticeId, code = SystemNoticeCode.Interrupted)
            } else {
                projector.finalizeRun(runId, finalizedText)
            }
        }
        val restrictedHandoff = owner.onDeviceOnly == true || (listOfNotNull(owner.promptSupplement) + owner.supplements).any {
            LongMessagePromptOptimization.requiresLocalProcessing(AgentFileReferencePromptCodec.parse(it.text).request)
        }
        if (interrupted && (restrictedHandoff || checkpoint.contextSnapshot != null || checkpoint.transcript.isNotEmpty())) {
            val workflow = runCatching { GoalPlanNotepadStore.get(appContext).snapshot(conversationId) }.getOrNull()
            val decision = AgentContextRestore.decide(
                snapshot = checkpoint.contextSnapshot,
                runId = runId,
                ledgerRunId = NexoRunMapper.canonicalRunId(runId).value,
                conversationId = conversationId,
                scopeId = conversationId,
                mode = workflow?.mode?.name,
                goalId = workflow?.goal?.goalId?.value,
                goalRevision = workflow?.goal?.revision ?: 0,
                planRevision = workflow?.plan?.revision ?: 0,
            )
            decision.failure?.let { code ->
                AndroidAgentLogger.warnThrottled("context_link_restore_rejected") {
                    "Context link rejected at restore: layer=${decision.layer?.name} code=$code"
                }
            }
            streamStore.applyConversationHistoryResult(
                runId, checkpoint.transcript, decision.snapshot, true,
                if (restrictedHandoff) true else owner.onDeviceOnly,
            )
        }
        sessionStore.conversationsById[conversationId]?.let { state ->
            sessionStore.updateConversation(conversationId, RoleplayConversationReducer.linkRun(state, runId))
        }
        streamStore.setConversationStreaming(runId, false)
        projector.clearRun(runId)
        streamStore.runStore.remove(runId)
        streamStore.publishStreamState()
        sessionStore.putUpdatedAt(conversationId, checkpoint.updatedAt)
        return true
    }

    private fun startReattachedRun(
        runId: String,
        conversationId: String,
        operation: String,
        rewriteTargetMessageId: String? = null,
    ) {
        val existing = sessionStore.conversationsById[conversationId] ?: return
        if (AgentRuntimeHistoryReducer.wasApplied(existing, runId) ||
            !streamStore.runStore.register(runId, conversationId)
        ) return
        val restored = if (operation == AgentRuntimeWire.OP_REWRITE_REPLY) {
            RoleplayConversationReducer.restorePendingRewrite(existing, runId, rewriteTargetMessageId)
        } else existing
        sessionStore.updateConversation(
            conversationId,
            restored.copy(isStreaming = true, isCompacting = operation == AgentRuntimeWire.OP_COMPACT),
        )
        streamStore.publishStreamState()
        searchArchiveStore.refreshConversationSummaries()
        val observationJob = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
            fun attach(): AgentRuntimeClient.AttachOutcome = try {
                client.attachRun(
                    runId = runId,
                    onReplay = { events -> streamStore.restoreRunEvents(runId, events) },
                    onEvent = { event -> streamStore.enqueueRunEvent(runId, event) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Run reattachment failed: type=${failure.safeLogType()}")
                AgentRuntimeClient.AttachOutcome.Unavailable
            }
            var outcome = attach()
            for (retryDelay in listOf(250L, 750L)) {
                if (outcome != AgentRuntimeClient.AttachOutcome.Unavailable) break
                delay(retryDelay)
                outcome = attach()
            }
            when (outcome) {
                is AgentRuntimeClient.AttachOutcome.Completed -> withContext(Dispatchers.Main) {
                    streamStore.applyRunResult(runId = runId, result = outcome.result, acknowledgeRuntimeResult = true)
                }
                AgentRuntimeClient.AttachOutcome.NotActive -> {
                    withContext(Dispatchers.Main) {
                        streamStore.setConversationStreaming(runId, false)
                        streamStore.runStore.remove(runId)
                        streamStore.publishStreamState()
                    }
                    recoverRuntimeRuns()
                    withContext(Dispatchers.Main) {
                        if (streamStore.runStore.activeRunId(conversationId) == null) {
                            sessionStore.abortPendingConversationDelete(conversationId)
                        }
                    }
                }
                AgentRuntimeClient.AttachOutcome.Unavailable -> withContext(Dispatchers.Main) {
                    streamStore.setConversationStreaming(runId, false)
                    streamStore.runStore.remove(runId)
                    streamStore.publishStreamState()
                    sessionStore.abortPendingConversationDelete(conversationId)
                    searchArchiveStore.refreshConversationSummaries()
                }
            }
        }
        streamStore.runStore.observe(runId, observationJob)
        observationJob.start()
    }

    /** Continues an interrupted chat from its recovered question and checkpoint history. */
    suspend fun resumeRecoveredRunInput(
        request: RunInputRequest,
        answer: String,
        retryPendingDispatch: Boolean = false,
    ): Boolean {
        val text = answer.trim()
        if (!retryPendingDispatch && request.part.deadlineAtMillis?.let { System.currentTimeMillis() > it } == true) return false
        val answerLabel = if (request.part.questions.isNotEmpty()) {
            val forms = runCatching { RunInputForms.answer(request.part.questions, text) }.getOrNull() ?: return false
            RunInputForms.summary(request.part.questions, forms)
        } else {
            if (text.isEmpty() || text.length > 4000 || !request.part.allowFreeText && text !in request.part.options) return false
            text
        }
        if (request.source == RunSource.MEETING_HOST || request.source == RunSource.MEETING_PARTICIPANT) {
            return MeetingRunCoordinator.resumeInput(appContext, request, text)
        }
        val conversationId = request.conversationId ?: return false
        return sessionStore.withLoadedConversations(setOf(conversationId)) {
            withContext(Dispatchers.Main.immediate) {
                if (conversationId in streamStore.pendingConversationDeletes) return@withContext false
                val state = sessionStore.conversationsById[conversationId] ?: return@withContext false
                if (state.isStreaming || state.isCompacting) return@withContext false
                val continuation = withContext(Dispatchers.IO) {
                    RecoveredRunInputStore(appContext).use { store ->
                        if (retryPendingDispatch) store.retryPending(appContext, request.part.requestId, request.runId)
                        else store.prepare(appContext, request, text, state.history)
                    }
                } ?: return@withContext false
                val current = sessionStore.conversationsById[conversationId] ?: return@withContext false
                if (current.isStreaming || current.isCompacting || conversationId in streamStore.pendingConversationDeletes) {
                    return@withContext false
                }
                val notice = if (continuation.exact) "补充回答（恢复原工具结果）\n" else
                    "补充回答（旧记录无法恢复原工具调用；本轮仅核对资料与整理答复，未重放操作）\n"
                runLauncher.launchConversationRun(
                    RunLaunchParams(
                        conversationId = conversationId,
                        runId = continuation.runId,
                        prompt = continuation.requestId,
                        images = emptyList(),
                        history = continuation.messages,
                        userHistoryMessage = null,
                        messages = current.messages + UserMessageUi(id = "user-${continuation.runId}", content = notice + answerLabel),
                        state = current.copy(
                            workflowMode = continuation.workflowMode?.let { modeName ->
                                WorkflowMode.entries.firstOrNull { it.name.equals(modeName, ignoreCase = true) }
                            } ?: current.workflowMode,
                        ),
                        reasoningEffort = current.reasoningEffort,
                        operation = AgentRuntimeWire.OP_RESUME_INPUT,
                        inheritedOnDeviceOnly = continuation.onDeviceOnly,
                    ),
                )
            }
        }
    }
}
