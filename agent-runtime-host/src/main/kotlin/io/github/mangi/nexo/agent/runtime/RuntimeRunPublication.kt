package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentContextLink
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentModelExecutionException
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentModelResponse
import io.github.mangi.nexo.agent.workflow.WorkflowStoreEngine
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.run.RunSettlement
import org.json.JSONObject

/** Producer side of the live gateway. Does not expose run submission or approval commands. */
interface RuntimeRunEvents {
    fun onAgentEvent(runId: RunId, event: AgentEvent)
    fun onApprovalSuspended(runId: RunId, request: PendingApprovalRequest)
    fun onLiveEvent(runId: RunId, state: RunState, eventType: RunEventType, payloadJson: String = "{}")
}

/** Publishes conversation results and links resumed executions to their original ledger entry. */
class RuntimeRunPublication<Guard>(
    private val gateway: () -> RuntimeRunEvents,
    private val journal: () -> RuntimeJournalStore,
    private val workflow: () -> WorkflowStoreEngine,
    private val archive: AgentRunArchiveStore,
    private val logger: AgentLogger,
    private val warnThrottled: (String, () -> String) -> Unit,
    private val onAcceptedEvent: (AgentEvent, Guard?) -> Unit,
    private val snapshotRequest: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunRequest,
    private val persistArtifacts: suspend (
        AgentRuntimeWire.RunRequest,
        AgentRuntimeWire.RunResult,
        List<AgentEvent>,
    ) -> Unit,
    private val clearOtp: (String) -> Unit,
    private val clearGrants: (String) -> Unit,
) {
    fun originId(resumedFrom: String?, current: RunId): RunId? =
        resumedFrom?.takeIf(String::isNotBlank)?.let { originId ->
            if (originId.startsWith("run-")) RunId(originId) else NexoRunMapper.canonicalRunId(originId)
        }?.takeIf { it != current }

    fun acceptEvent(
        session: AgentRuntimeSession,
        event: AgentEvent,
        archivedEvents: MutableList<AgentEvent>?,
        entrySurfaceGuard: Guard?,
        checkpointRecorder: AgentRunCheckpointRecorder?,
        canonicalRunId: RunId? = null,
        originCanonicalRunId: RunId? = null,
    ) {
        checkpointRecorder?.accept(event)
        if (!session.emit(event)) return
        archive.record(archivedEvents, event)
        if (canonicalRunId != null || originCanonicalRunId != null) {
            runCatching {
                val gateway = gateway()
                canonicalRunId?.let { gateway.onAgentEvent(it, event) }
                originCanonicalRunId?.let { gateway.onAgentEvent(it, event) }
            }
        }
        if (event is AgentEvent.ModelRetryScheduled) {
            logger.warn("Agent runtime event: ${event.toLogLine()}")
        } else if (event !is AgentEvent.AssistantBlockDelta) {
            logger.debug { "Agent runtime event: ${event.toLogLine()}" }
        }
        runCatching { onAcceptedEvent(event, entrySurfaceGuard) }
            .onFailure { throwable ->
                warnThrottled("runtime_event_projection_failed") {
                    "Agent runtime event projection failed: type=${throwable.safeLogType()}"
                }
            }
    }

    suspend fun suspended(
        canonicalId: RunId,
        originCanonical: RunId?,
        pending: PendingApprovalRequest,
        suspendedResult: AgentRuntimeWire.RunResult,
        entrySurfaceGuard: Guard?,
    ): RuntimeExecutionOutcome<Guard> {
        val gateway = gateway()
        gateway.onApprovalSuspended(canonicalId, pending)
        originCanonical?.let { origin ->
            gateway.onApprovalSuspended(origin, pending)
            runCatching { journal().commitApprovalSuspended(origin, pending) }
        }
        return RuntimeExecutionOutcome(
            result = suspendedResult, entrySurfaceGuard = entrySurfaceGuard,
            shouldUpdateHost = false, suspendedForApproval = true,
        )
    }

    fun failed(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
        throwable: Throwable,
        cancelled: Boolean,
        executionPhase: String,
        memoryConversationId: String?,
        archivedEvents: MutableList<AgentEvent>?,
        entrySurfaceGuard: Guard?,
        checkpointRecorder: AgentRunCheckpointRecorder?,
    ): AgentRuntimeWire.RunResult {
        val runController = session.controller
        if (!cancelled) {
            warnThrottled("runtime_${executionPhase}_${throwable.safeLogType()}") {
                "Agent runtime failed: phase=$executionPhase type=${throwable.safeLogType()}"
            }
        }
        val modelFailure = throwable as? AgentModelExecutionException
        val failureScopeId = memoryConversationId ?: request.handoff
            ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }?.takeIf { it.isNotBlank() }
        val pause = (runController.abortFailure as? AgentRunPauseException)?.pause ?: (throwable as? AgentRunPauseException)?.pause
        val failedPolicy = runController.workflowPolicy
        if (failedPolicy != null && failedPolicy.mode !in setOf(RunMode.CHAT, RunMode.SIMPLE)) {
            val code = (throwable as? AgentModelFailure)?.code ?: (modelFailure?.cause as? AgentModelFailure)?.code
                ?: (runController.abortFailure as? AgentModelFailure)?.code.orEmpty()
            runCatching {
                workflow().interrupt(
                    failedPolicy, if (cancelled) "用户停止了本次运行" else throwable.message.orEmpty(),
                    budget = "BUDGET" in code, input = code == "WORKFLOW_INPUT_UNANSWERED",
                )
            }.onFailure { warnThrottled("workflow_interruption_save_failed") { "Unable to save workflow interruption" } }
        }
        val message = if (cancelled) "已停止" else pause?.let { (runController.abortFailure as? AgentRunPauseException)?.message }
            ?: throwable.message ?: throwable.javaClass.simpleName
        if (cancelled) {
            logger.info("Agent runtime stopped")
        } else {
            val requestFailure = modelFailure?.cause as? AgentModelFailure
            logger.error(
                "Agent runtime failed: type=${throwable.safeLogType()}, model_code=${requestFailure?.code.orEmpty()}, cause_type=${requestFailure?.cause?.safeLogType().orEmpty()}",
                throwable,
            )
            val event = AgentEvent.RunFailed(message)
            runCatching { acceptEvent(session, event, archivedEvents, entrySurfaceGuard, checkpointRecorder) }
                .onFailure { checkpointFailure ->
                    logger.error("Agent runtime failure checkpoint failed: type=${checkpointFailure.safeLogType()}")
                    session.emit(event)
                }
        }
        return AgentRuntimeWire.RunResult(
            runId = request.runId, ok = false, content = "", error = message,
            failureCode = pause?.let { "A2A_${it.kind}" } ?: (runController.abortFailure as? AgentModelFailure)?.code
                ?: (modelFailure?.cause as? AgentModelFailure)?.code ?: (throwable as? AgentModelFailure)?.code,
            reasoningContent = modelFailure?.reasoningContent.orEmpty(),
            transcript = modelFailure?.transcript?.takeIf { it.isNotEmpty() } ?: session.transcript,
            contextSnapshot = modelFailure?.contextSnapshot?.let { linkContext(it, request, failureScopeId, failureScopeId) }
                ?: session.contextSnapshot,
            operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId, pause = pause,
        )
    }

    fun linkContext(
        snapshot: AgentContextSnapshot,
        request: AgentRuntimeWire.RunRequest,
        conversationId: String?,
        workflowScopeId: String?,
    ): AgentContextSnapshot {
        val linked = snapshot.copy(operationId = request.runId)
        val scope = workflowScopeId?.takeIf { it.isNotBlank() } ?: return linked
        val workflow = runCatching { workflow().snapshot(scope) }.getOrNull() ?: return linked
        return linked.copy(
            link = AgentContextLink.create(
                runId = request.runId,
                ledgerRunId = NexoRunMapper.canonicalRunId(request.runId).value,
                conversationId = conversationId?.takeIf { it.isNotBlank() } ?: scope,
                scopeId = scope,
                compactedThrough = snapshot.coveredUserTurns,
                messages = snapshot.messages,
                checkpointRef = AgentContextLink.runtimeCheckpointRef(request.runId),
                mode = workflow.mode.name,
                goalId = workflow.goal?.goalId?.value,
                goalRevision = workflow.goal?.revision ?: 0,
                planRevision = workflow.plan?.revision ?: 0,
            ),
        )
    }

    suspend fun settle(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
        canonicalId: RunId,
        originCanonical: RunId?,
        result: AgentRuntimeWire.RunResult,
        response: AgentModelResponse.Text?,
        cancelled: Boolean,
        archivedEvents: MutableList<AgentEvent>?,
        checkpointRecorder: AgentRunCheckpointRecorder?,
        entrySurfaceGuard: Guard?,
    ): RuntimeExecutionOutcome<Guard> {
        val settlement = RunSettlement.settleSuspend(
            surface = RunSettlement.Surface.CONVERSATION,
            result = result,
            response = response,
            isTerminal = { session.isTerminal },
            terminalResult = { session.terminalResult },
            succeeded = AgentRuntimeWire.RunResult::ok,
            snapshotRequest = {
                runCatching { snapshotRequest(request) }.getOrElse { failure ->
                    logger.error("Agent runtime request snapshot failed: type=${failure.safeLogType()}")
                    request
                }
            },
            complete = { attempted, persist -> session.completeSuspend(attempted, persist) },
            persist = { completed, published -> persistArtifacts(completed, published, archive.snapshot(archivedEvents)) },
            onPersistFailure = { logger.error("Agent runtime artifact persistence failed: type=${it.safeLogType()}") },
            sealCheckpoint = { checkpointRecorder?.seal() },
            onSealFailure = { logger.error("Agent runtime checkpoint seal failed: type=${it.safeLogType()}") },
            cancelled = cancelled,
            archiveCancelled = { attempted -> persistArtifacts(snapshotRequest(request), attempted, archive.snapshot(archivedEvents)) },
            onCancelArchiveFailure = { logger.error("Agent runtime cancelled result persistence failed: type=${it.safeLogType()}") },
        )
        // Terminal cleanup: wipe in-memory OTP vault and per-run approval grants.
        clearOtp(request.runId)
        clearOtp(canonicalId.value)
        clearGrants(request.runId)
        clearGrants(canonicalId.value)
        val finalState = when {
            cancelled -> RunState.CANCELLED
            settlement.result.ok -> RunState.SUCCEEDED
            else -> RunState.FAILED
        }
        val finalType = when (finalState) {
            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
            RunState.SUCCEEDED -> RunEventType.RUN_SUCCEEDED
            else -> RunEventType.RUN_FAILED
        }
        val gateway = gateway()
        gateway.onLiveEvent(canonicalId, finalState, finalType)
        originCanonical?.let { origin ->
            runCatching {
                journal().commitLinkedTerminal(
                    runId = origin,
                    finalState = finalState,
                    resumedRunId = canonicalId.value,
                    errorCode = settlement.result.failureCode,
                )
            }
            gateway.onLiveEvent(
                origin,
                finalState,
                finalType,
                JSONObject().put("resumed_run_id", canonicalId.value).toString(),
            )
        }
        return RuntimeExecutionOutcome(settlement.result, entrySurfaceGuard, settlement.completedRequest, settlement.response, settlement.shouldUpdateHost)
    }
}
