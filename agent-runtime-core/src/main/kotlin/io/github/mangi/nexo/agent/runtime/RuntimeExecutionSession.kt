package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolBatchRecovery
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.run.RunSession

/** Binds one run's wire types, ledger, and controller to the run module's session lifecycle. */
open class RuntimeExecutionSession<C : RunLifecycle> protected constructor(
    val runId: String,
    val controller: C,
    private val replayVerdict: (String) -> ReplayVerdict,
    eventSink: ((AgentEvent) -> Unit)? = null,
    resultSink: ((AgentRuntimeWire.RunResult) -> Unit)? = null,
    private val operation: String = AgentRuntimeWire.OP_CHAT,
    beforeTerminalPublish: (AgentRuntimeWire.RunResult) -> Unit = {},
    val telemetry: AgentRunTelemetry? = null,
    eventRecorder: ((AgentEvent) -> Unit)? = null,
    terminalRecorder: ((AgentRuntimeWire.RunResult) -> Unit)? = null,
    private val executionStartRecorder: () -> Unit = {},
    checkpointRecorder: (List<ConversationMessage>, AgentContextSnapshot?) -> Unit = { _, _ -> },
    private val inputRecorder: (List<ConversationMessage>, String, Int) -> Unit = { _, _, _ -> },
    val executionRequest: RunRequest? = null,
    private val approvalSuspensionRecorder: ((PendingApprovalRequest, List<ConversationMessage>, AgentContextSnapshot?) -> Unit)? = null,
) {
    private val searchSuggestionsBudget = SearchSuggestionsBudget()
    private val session = RunSession<AgentEvent, AgentRuntimeWire.RunResult, List<ConversationMessage>, AgentContextSnapshot>(
        runId = runId,
        initialTranscript = emptyList<ConversationMessage>(),
        resultRunId = AgentRuntimeWire.RunResult::runId,
        projectForReplay = AgentEvent::replayProjection,
        replacePreviousWithSameKey = { event ->
            (event as? AgentEvent.SubagentProgress)?.let { it.round to it.toolCallId }
        },
        mergeAdjacent = ::mergeAdjacentDeltas,
        isLiveOnly = { false },
        admitEvent = {
            it !is AgentEvent.SearchSuggestions || searchSuggestionsBudget.accept(it.round, it.index, it.html)
        },
        observeEvent = { telemetry?.accept(it) },
        recordEvent = eventRecorder ?: {},
        recordCheckpoint = checkpointRecorder,
        recordTerminal = terminalRecorder ?: {},
        terminalRecordFailure = { result, failure ->
            result.copy(
                ok = false,
                failureCode = if (result.failureCode == "WAITING_FOR_APPROVAL") "APPROVAL_RECORD_FAILED" else result.failureCode,
                pause = null,
                error = (failure as? EffectReviewPendingException)?.message
                    ?: "执行结果记录未完成；已发生的操作状态需要核对，请勿从头重复执行",
            )
        },
        beforeTerminalPublish = beforeTerminalPublish,
        afterTerminalPublish = searchSuggestionsBudget::clear,
        initialEventSink = eventSink,
        initialResultSink = resultSink,
    )
    private val approvalObserver = controller.observeApprovals { change ->
        emit(AgentEvent.ApprovalChanged(change.id, change.toolName, change.phase))
    }

    val transcript: List<ConversationMessage> get() = session.transcript
    val contextSnapshot: AgentContextSnapshot? get() = session.contextSnapshot
    val terminalResult: AgentRuntimeWire.RunResult? get() = session.terminalResult
    val isTerminal: Boolean get() = session.isTerminal
    val isCommitting: Boolean get() = session.isCommitting

    fun updateTranscript(messages: List<ConversationMessage>) = session.updateTranscript(messages)
    fun updateContext(snapshot: AgentContextSnapshot) = session.updateContext(snapshot)
    fun beginExecution() = session.beforeExecution(executionStartRecorder)

    fun prepareInput(request: AgentRuntimeWire.RunRequest) = session.prepareInput {
        inputRecorder(request.history, request.prompt, request.images.size)
    }

    fun emit(event: AgentEvent): Boolean = session.emit(event)

    fun attach(
        eventSink: (AgentEvent) -> Unit,
        resultSink: (AgentRuntimeWire.RunResult) -> Unit,
        onReplayComplete: () -> Unit = {},
    ): Boolean = session.attach(eventSink, resultSink, onReplayComplete)

    fun steer(text: String): Boolean = session.steer { operation == AgentRuntimeWire.OP_CHAT && controller.steer(text) }

    fun <T : AgentEvent> steer(
        text: String,
        sourcePluginIds: Set<String> = emptySet(),
        sourcePluginRequestIds: Set<String> = emptySet(),
        existing: () -> T? = { null },
        canAdmit: () -> Boolean = { true },
        eventFactory: () -> T,
    ): T? = session.steer(
        existing = existing,
        admit = { operation == AgentRuntimeWire.OP_CHAT && canAdmit() &&
            controller.steer(text, sourcePluginIds, sourcePluginRequestIds) },
        createEvent = eventFactory,
    )

    fun complete(
        result: AgentRuntimeWire.RunResult,
        beforePublish: (AgentRuntimeWire.RunResult) -> Unit = {},
    ): Boolean = session.complete(
        result = result,
        persistResult = beforePublish,
        finish = { telemetry?.finish(it.ok, controller.isUserCancelled) },
        stopObserving = approvalObserver::close,
    )

    suspend fun completeSuspend(
        result: AgentRuntimeWire.RunResult,
        beforePublish: suspend (AgentRuntimeWire.RunResult) -> Unit = {},
    ): Boolean = session.completeSuspend(
        result = result,
        persistResult = beforePublish,
        finish = { telemetry?.finish(it.ok, controller.isUserCancelled) },
        stopObserving = approvalObserver::close,
    )

    suspend fun suspendForApproval(
        pending: PendingApprovalRequest,
        beforePublish: suspend (AgentRuntimeWire.RunResult) -> Unit = {},
    ): AgentRuntimeWire.RunResult {
        var suspendedResult: AgentRuntimeWire.RunResult? = null
        try {
            check(session.suspendForApproval(
                createResult = { transcript, context ->
                    AgentRuntimeWire.RunResult(
                        runId = runId,
                        ok = false,
                        content = "",
                        error = "操作已转入待审批收件箱，任务已挂起等待确认",
                        failureCode = "WAITING_FOR_APPROVAL",
                        transcript = transcript,
                        contextSnapshot = context,
                        operation = operation,
                        pause = AgentRuntimeWire.RunPause(
                            kind = AgentRuntimeWire.RunPause.KIND_APPROVAL_SUSPENDED,
                            reason = "操作已转入待审批收件箱，等待确认后恢复执行",
                            pendingCallId = pending.approvalId,
                            pendingTool = pending.toolName,
                            pendingArgumentsDigest = pending.argumentsDigest,
                        ),
                    ).also { suspendedResult = it }
                },
                recordSuspension = { savedTranscript, savedContext ->
                    val persist = checkNotNull(approvalSuspensionRecorder) { "APPROVAL_RECORDER_UNAVAILABLE" }
                    persist(pending, savedTranscript, savedContext)
                },
                beforePublish = beforePublish,
                stopObserving = approvalObserver::close,
            )) { "RUN_ALREADY_FINISHED" }
        } catch (failure: Throwable) {
            if (suspendedResult == null || session.terminalResult !== suspendedResult) throw failure
            io.github.mangi.nexo.core.AndroidAgentLogger.error("Approval checkpoint callback failed", failure)
        }
        return checkNotNull(suspendedResult)
    }

    fun fail(reason: String): Boolean = complete(
        AgentRuntimeWire.RunResult(
            runId = runId,
            ok = false,
            content = "",
            error = reason,
            contextSnapshot = contextSnapshot,
            transcript = AgentToolBatchRecovery.completeInterrupted(transcript, replayVerdict),
            operation = operation,
        ),
    )

    fun cancel(reason: String): Boolean = session.cancel(
        createResult = { transcript, context ->
            AgentRuntimeWire.RunResult(
                runId = runId,
                ok = false,
                content = "",
                error = reason,
                contextSnapshot = context,
                transcript = AgentToolBatchRecovery.completeInterrupted(transcript, replayVerdict),
                operation = operation,
            )
        },
        stop = {
            controller.cancel()
            approvalObserver.close()
        },
        finish = { telemetry?.finish(ok = false, cancelled = true) },
    )

    private fun mergeAdjacentDeltas(previous: AgentEvent, next: AgentEvent): AgentEvent? {
        if (previous !is AgentEvent.AssistantBlockDelta || next !is AgentEvent.AssistantBlockDelta ||
            previous.round != next.round || previous.kind != next.kind || previous.index != next.index
        ) return null
        return previous.copy(deltaChars = previous.deltaChars + next.deltaChars, delta = previous.delta + next.delta)
    }
}
