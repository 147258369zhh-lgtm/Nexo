package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.matchesDecision
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunCommand
import io.github.zhh_lgtm.nexo.kernel.api.RunCommandResult
import io.github.zhh_lgtm.nexo.kernel.api.RunEventEnvelope
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunGateway
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.kernel.api.RunStatusSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunSubmission
import io.github.zhh_lgtm.nexo.run.RunEventBus
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Android implementation of [RunGateway] coordinating the live [RunEventBus], single-truth
 * [RunJournal] (`nexo_run.db`), and cross-process [AgentRuntimeClient] / in-process [LiveService].
 */
class AndroidRunGateway(
    context: Context,
    private val service: LiveService,
    private val resolveRuntimeConfig: suspend (String?) -> ModelConfig?,
    val approvals: RuntimeApprovalSuspensions = service.approvals,
) : RunGateway, RuntimeRunEvents {
    /** Only the process service owns live runs. Unavailable operations use the existing IPC path. */
    interface LiveService {
        val approvals: RuntimeApprovalSuspensions
        fun submitFromGateway(request: AgentRuntimeWire.RunRequest): Boolean
        fun findLiveRun(canonicalId: RunId, rawRunId: String): RuntimeRunHandle<AgentRuntimeSession>?
        fun cancelLiveRun(runId: String)
        suspend fun dispatchApprovalDecisionIfActive(payload: AgentRuntimeWire.ApprovalDecisionPayload): Boolean
    }

    private val appContext = context.applicationContext ?: context
    private val journal = RunJournal.get(appContext)
    private val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
    private val dispatchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val eventBus: RunEventBus = sharedBus

    private val snapshots = ConcurrentHashMap<String, RunStatusSnapshot>()
    private val _activeRuns = MutableStateFlow<List<RunStatusSnapshot>>(emptyList())
    val activeRunsFlow: StateFlow<List<RunStatusSnapshot>> = _activeRuns.asStateFlow()

    override suspend fun submit(submission: RunSubmission): RunId {
        val runId = submission.request.runId
        val wireRequest = buildWireRequestFromSubmission(submission)
        val now = System.currentTimeMillis()
        val initial = RunStatusSnapshot(
            runId = runId,
            state = RunState.ADMITTED,
            lastSequence = 0L,
            updatedAtMs = now,
        )
        snapshots[runId.value] = initial
        val envelope = eventBus.publish(
            runId = runId,
            type = RunEventType.RUN_ADMITTED,
            state = RunState.ADMITTED,
            payloadJson = JSONObject().put("source", submission.request.source.name).toString(),
            createdAtMs = now,
        )
        updateSnapshot(runId, RunState.ADMITTED, envelope.seq, now, pendingApprovalId = null)
        if (wireRequest != null) {
            if (!service.submitFromGateway(wireRequest)) {
                dispatchScope.launch {
                    try {
                        val result = client.runSuspend(wireRequest, onEvent = { ev -> onAgentEvent(runId, ev) })
                        val state = when {
                            result.failureCode == "WAITING_FOR_APPROVAL" -> RunState.WAITING_FOR_APPROVAL
                            result.ok -> RunState.SUCCEEDED
                            result.error == "已停止" -> RunState.CANCELLED
                            else -> RunState.FAILED
                        }
                        val type = when (state) {
                            RunState.WAITING_FOR_APPROVAL -> RunEventType.APPROVAL_SUSPENDED
                            RunState.SUCCEEDED -> RunEventType.RUN_SUCCEEDED
                            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
                            else -> RunEventType.RUN_FAILED
                        }
                        if (snapshots[runId.value]?.state?.let { it !in TERMINAL_STATES } != false) {
                            onLiveEvent(runId, state, type)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AndroidAgentLogger.warnThrottled("gateway_submit_dispatch_failed") {
                            "AndroidRunGateway dispatch failed: type=${failure.safeLogType()}"
                        }
                        onLiveEvent(runId, RunState.FAILED, RunEventType.RUN_FAILED)
                    }
                }
            }
        }
        return runId
    }

    private suspend fun buildWireRequestFromSubmission(submission: RunSubmission): AgentRuntimeWire.RunRequest? {
        SuspendedRunRequestStore.decodeSubmission(submission.payloadJson, submission.runId)?.let { return it }
        val payloadObj = submission.payloadJson.takeIf(String::isNotBlank)?.let {
            runCatching { JSONObject(it) }.getOrNull()
        }
        val prompt = payloadObj?.optString("prompt")?.takeIf(String::isNotBlank)
            ?: submission.metadata["prompt"]?.takeIf(String::isNotBlank)
            ?: return null
        val modelId = payloadObj?.optString("model_id")?.takeIf(String::isNotBlank)
            ?: submission.metadata["model_id"]?.takeIf(String::isNotBlank)
        val config = resolveRuntimeConfig(modelId) ?: return null
        val handoffSource = submission.metadata["handoff_source"]?.takeIf(String::isNotBlank)
            ?: submission.request.source.name.lowercase()
        val handoffPayload = submission.metadata["handoff_payload"]
            ?: submission.request.sessionId?.value
            ?: submission.runId.value
        return AgentRuntimeWire.RunRequest(
            runId = submission.runId.value,
            prompt = prompt,
            config = config,
            images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff(
                id = submission.runId.value,
                source = handoffSource,
                payload = handoffPayload,
            ),
        )
    }

    override fun events(runId: RunId, afterSequence: Long): Flow<RunEventEnvelope> = flow {
        val target = resolveRunId(runId)
        if (eventBus.latestSequence(target) >= 0L) {
            emitAll(eventBus.events(target, afterSequence))
            return@flow
        }
        val persisted = journal.timeline(target, afterSequence = afterSequence, limit = 500)
        persisted.forEach { commit ->
            emit(
                RunEventEnvelope(
                    runId = target,
                    seq = commit.event.sequence,
                    createdAtMs = commit.event.createdAt,
                    type = commit.event.type,
                    state = commit.event.state ?: RunState.RUNNING,
                    payloadJson = JSONObject()
                        .put("fact_key", commit.fact.key)
                        .put("tool_name", commit.fact.toolName ?: JSONObject.NULL)
                        .put("error_code", commit.fact.errorCode ?: JSONObject.NULL)
                        .put("payload_ref", commit.fact.payloadRef ?: JSONObject.NULL)
                        .toString(),
                ),
            )
        }
    }

    override suspend fun command(runId: RunId, command: RunCommand): RunCommandResult {
        val canonical = resolveRunId(runId)
        val liveRun = service.findLiveRun(canonical, runId.value)
        val rawRunId = liveRun?.runId ?: runId.value
        return when (command) {
            is RunCommand.Pause -> {
                if (liveRun == null) {
                    return RunCommandResult(false, canonical, null, "RUN_NOT_ACTIVE", "任务未在当前进程运行")
                }
                liveRun.session.controller.pause()
                recordState(canonical, RunState.PAUSED, RunEventType.RUN_PAUSED, "{}")
                RunCommandResult(true, canonical, RunState.PAUSED, "PAUSED", "已暂停任务")
            }

            is RunCommand.Resume -> {
                if (liveRun == null) {
                    return RunCommandResult(false, canonical, null, "RUN_NOT_ACTIVE", "任务未在当前进程运行")
                }
                liveRun.session.controller.resume()
                recordState(canonical, RunState.RUNNING, RunEventType.RUN_RESUMED, "{}")
                RunCommandResult(true, canonical, RunState.RUNNING, "RESUMED", "已恢复任务")
            }

            is RunCommand.Supplement -> {
                val accepted = if (liveRun != null) {
                    liveRun.supplement(command.text, command.queueId) != null
                } else {
                    client.supplementSuspend(rawRunId, command.text, command.queueId) ==
                        AgentRuntimeClient.SupplementOutcome.ACCEPTED
                }
                RunCommandResult(
                    accepted = accepted,
                    runId = canonical,
                    state = snapshots[canonical.value]?.state,
                    reasonCode = if (accepted) "SUPPLEMENT_ACCEPTED" else "SUPPLEMENT_NOT_ACCEPTING",
                    message = if (accepted) "已提交补充说明" else "当前任务不接受补充说明",
                )
            }

            is RunCommand.Cancel -> {
                val cancellation = approvals.cancel(appContext, rawRunId)
                if (cancellation == io.github.mangi.nexo.data.repository.ApprovalCancellation.Transferred) {
                    return RunCommandResult(false, canonical, journal.findRun(canonical)?.state, "APPROVAL_TRANSFERRED")
                }
                if (liveRun != null) {
                    service.cancelLiveRun(liveRun.runId)
                } else if (cancellation == io.github.mangi.nexo.data.repository.ApprovalCancellation.NotWaiting) {
                    client.cancelRunSuspend(rawRunId)
                }
                recordState(
                    canonical,
                    RunState.CANCELLED,
                    RunEventType.RUN_CANCELLED,
                    JSONObject().put("reason", command.reason).toString(),
                    terminal = true,
                )
                RunCommandResult(true, canonical, RunState.CANCELLED, "CANCELLED", "已请求取消任务")
            }

            is RunCommand.Approve -> handleApprovalDecision(
                canonical = canonical,
                approvalId = command.approvalId,
                approved = true,
                scope = command.scope,
                reason = null,
                decidedAtMs = command.decidedAtMs,
            )

            is RunCommand.Reject -> handleApprovalDecision(
                canonical = canonical,
                approvalId = command.approvalId,
                approved = false,
                scope = ApprovalGrantScope.ONCE,
                reason = command.reason,
                decidedAtMs = command.decidedAtMs,
            )
        }
    }

    override suspend fun status(runId: RunId): RunStatusSnapshot? {
        snapshots[runId.value]?.let { return it }
        val canonical = canonicalId(runId)
        snapshots[canonical.value]?.let { return it }
        val persisted = journal.findRun(canonical) ?: journal.findRun(runId) ?: return null
        return RunStatusSnapshot(
            runId = persisted.request.runId,
            state = persisted.state,
            lastSequence = persisted.lastSequence,
            updatedAtMs = persisted.updatedAt,
        )
    }

    override suspend fun activeRuns(): List<RunStatusSnapshot> = _activeRuns.value

    override fun onLiveEvent(runId: RunId, state: RunState, eventType: RunEventType, payloadJson: String) {
        val canonical = canonicalId(runId)
        val env = eventBus.publish(runId = canonical, type = eventType, state = state, payloadJson = payloadJson)
        val terminal = state in TERMINAL_STATES
        updateSnapshot(
            canonical,
            state,
            env.seq,
            env.createdAtMs,
            pendingApprovalId = snapshots[canonical.value]?.pendingApprovalId,
        )
        if (terminal) {
            eventBus.close(canonical)
        }
    }

    override fun onAgentEvent(runId: RunId, event: AgentEvent) {
        val canonical = canonicalId(runId)
        when (event) {
            is AgentEvent.AssistantBlockDelta -> {
                val env = eventBus.publish(
                    runId = canonical,
                    type = RunEventType.ASSISTANT_ITEM_STARTED,
                    state = RunState.RUNNING,
                    payloadJson = JSONObject()
                        .put("round", event.round)
                        .put("kind", event.kind.name)
                        .put("index", event.index)
                        .put("delta", event.delta)
                        .put("delta_chars", event.deltaChars)
                        .toString(),
                    isDelta = true,
                )
                updateSnapshot(canonical, RunState.RUNNING, env.seq, env.createdAtMs, pendingApprovalId = null)
            }
            is AgentEvent.ToolStarted -> {
                val env = eventBus.publish(
                    runId = canonical,
                    type = RunEventType.TOOL_ITEM_STARTED,
                    state = RunState.RUNNING,
                    payloadJson = JSONObject()
                        .put("round", event.round)
                        .put("tool_call_id", event.toolCallId)
                        .put("tool_name", event.name)
                        .toString(),
                )
                updateSnapshot(canonical, RunState.RUNNING, env.seq, env.createdAtMs, pendingApprovalId = null)
            }
            is AgentEvent.ToolFinished -> {
                val env = eventBus.publish(
                    runId = canonical,
                    type = RunEventType.TOOL_ITEM_COMPLETED,
                    state = RunState.RUNNING,
                    payloadJson = JSONObject()
                        .put("round", event.round)
                        .put("tool_call_id", event.toolCallId)
                        .put("tool_name", event.name)
                        .put("success", event.success ?: JSONObject.NULL)
                        .toString(),
                )
                updateSnapshot(canonical, RunState.RUNNING, env.seq, env.createdAtMs, pendingApprovalId = null)
            }
            is AgentEvent.RunStarted -> onLiveEvent(canonical, RunState.RUNNING, RunEventType.RUN_STARTED)
            else -> Unit
        }
    }

    override fun onApprovalSuspended(runId: RunId, request: PendingApprovalRequest) {
        val canonical = canonicalId(runId)
        val env = eventBus.publish(
            runId = canonical,
            type = RunEventType.APPROVAL_SUSPENDED,
            state = RunState.WAITING_FOR_APPROVAL,
            payloadJson = JSONObject()
                .put("approval_id", request.approvalId)
                .put("tool_name", request.toolName)
                .put("origin", request.origin)
                .put("risk_class", request.riskClass)
                .toString(),
        )
        updateSnapshot(
            canonical,
            RunState.WAITING_FOR_APPROVAL,
            env.seq,
            env.createdAtMs,
            pendingApprovalId = request.approvalId,
        )
    }

    private suspend fun handleApprovalDecision(
        canonical: RunId,
        approvalId: String,
        approved: Boolean,
        scope: ApprovalGrantScope,
        reason: String?,
        decidedAtMs: Long,
    ): RunCommandResult {
        val persisted = journal.findRun(canonical)
        val item = PendingApprovalInboxRepository(appContext).find(approvalId)
        if (item == null || !item.matchesDecision(canonical, approved, scope)) {
            return RunCommandResult(
                accepted = false,
                runId = canonical,
                state = persisted?.state ?: snapshots[canonical.value]?.state,
                reasonCode = "RESUME_UNAVAILABLE",
                message = "挂起任务上下文不可恢复，无法自动续跑，请重新发起任务",
            )
        }
        val effectiveRunId = item.runId
        val payload = AgentRuntimeWire.ApprovalDecisionPayload(
            runId = effectiveRunId,
            approvalId = approvalId,
            approved = approved,
            scope = scope,
            reason = reason,
        )

        val resumedInService = service.dispatchApprovalDecisionIfActive(payload) ||
            client.sendApprovalDecisionSuspend(payload)

        if (!approved) {
            if (!resumedInService && journal.commitApprovalDecision(
                    runId = canonical, approvalId = approvalId, toolName = item.toolName,
                    approved = false, scope = scope, reason = reason, nowMs = decidedAtMs,
                ) == null
            ) return RunCommandResult(false, canonical, persisted?.state, "RESUME_UNAVAILABLE")
            SuspendedRunRequestStore.delete(appContext, effectiveRunId)
            SuspendedRunRequestStore.delete(appContext, canonical.value)
            OtpPlaceholderVault.Default.clearRun(effectiveRunId)
            OtpPlaceholderVault.Default.clearRun(canonical.value)
            RunSessionApprovalGrants.clearRun(effectiveRunId)
            RunSessionApprovalGrants.clearRun(canonical.value)
            recordState(
                canonical,
                RunState.FAILED,
                RunEventType.RUN_FAILED,
                JSONObject().put("approval_id", approvalId).put("error_code", "APPROVAL_REJECTED").toString(),
                terminal = true,
            )
            return RunCommandResult(true, canonical, RunState.FAILED, "REJECTED", "已拒绝该审批并终止挂起任务")
        }

        if (!resumedInService) {
            return RunCommandResult(
                accepted = false,
                runId = canonical,
                state = persisted?.state ?: snapshots[canonical.value]?.state,
                reasonCode = "RESUME_UNAVAILABLE",
                message = "挂起任务上下文不可恢复，无法自动续跑，请重新发起任务",
            )
        }

        recordState(
            canonical,
            RunState.RUNNING,
            RunEventType.RUN_RESUMED,
            JSONObject().put("approval_id", approvalId).put("scope", scope.wireValue).toString(),
        )
        return RunCommandResult(
            accepted = true,
            runId = canonical,
            state = RunState.RUNNING,
            reasonCode = "APPROVED_RESUMED",
            message = "已批准并恢复任务执行",
        )
    }

    private fun recordState(
        runId: RunId,
        state: RunState,
        eventType: RunEventType,
        payloadJson: String,
        terminal: Boolean = false,
    ) {
        val env = eventBus.publish(runId = runId, type = eventType, state = state, payloadJson = payloadJson)
        updateSnapshot(runId, state, env.seq, env.createdAtMs, pendingApprovalId = null)
        if (terminal) eventBus.close(runId)
    }

    private fun updateSnapshot(
        runId: RunId,
        state: RunState,
        seq: Long,
        updatedAtMs: Long,
        pendingApprovalId: String?,
    ) {
        val snap = RunStatusSnapshot(
            runId = runId,
            state = state,
            lastSequence = seq,
            updatedAtMs = updatedAtMs,
            pendingApprovalId = pendingApprovalId,
        )
        if (state in TERMINAL_STATES) snapshots.remove(runId.value) else snapshots[runId.value] = snap
        _activeRuns.value = snapshots.values.sortedByDescending { it.updatedAtMs }
    }

    private fun resolveRunId(runId: RunId): RunId =
        if (eventBus.latestSequence(runId) >= 0L || snapshots.containsKey(runId.value)) runId else canonicalId(runId)

    private fun canonicalId(runId: RunId): RunId =
        if (runId.value.startsWith("run-")) runId else NexoRunMapper.canonicalRunId(runId.value)

    companion object {
        private val TERMINAL_STATES = setOf(RunState.SUCCEEDED, RunState.FAILED, RunState.CANCELLED, RunState.INTERRUPTED)
        private val sharedBus = RunEventBus()
        @Volatile private var shared: AndroidRunGateway? = null

        fun get(
            context: Context,
            service: LiveService,
            resolveRuntimeConfig: suspend (String?) -> ModelConfig?,
        ): AndroidRunGateway {
            val app = context.applicationContext ?: context
            shared?.takeIf { it.appContext === app }?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.appContext === app }
                    ?: AndroidRunGateway(app, service, resolveRuntimeConfig).also { shared = it }
            }
        }
    }
}
