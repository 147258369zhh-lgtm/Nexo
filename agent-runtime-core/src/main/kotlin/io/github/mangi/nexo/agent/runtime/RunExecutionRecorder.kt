package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.application.api.ExecutionStore
import io.github.zhh_lgtm.nexo.application.api.RunEventListener
import io.github.zhh_lgtm.nexo.kernel.api.*
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.mangi.nexo.data.repository.ExecutionLedger
import io.github.mangi.nexo.core.AndroidAgentLogger

/** Commits semantic boundaries before the runtime is allowed to publish or execute past them. */
abstract class RunExecutionRecorder protected constructor(
    private val store: ExecutionStore,
    val request: RunRequest,
    private val now: () -> Long = System::currentTimeMillis,
    private val listener: RunEventListener = RunEventListener {},
    private val onTerminal: () -> Unit = {},
    private val onBudgetRestricted: (RunId, String, RunBudget, GoalId) -> Unit = { _, _, _, _ -> },
    private val independentBudget: RunBudget? = null,
) {
    private val requestAttempts = mutableMapOf<Int, Int>()
    private var inputMessages=emptyList<ConversationMessage>()
    private var omittedInputImages=0
    private var approvalBinding: AutoCloseable? = null
    private var pauseBinding: AutoCloseable? = null
    private var workflowBinding: AutoCloseable? = null
    private var inputBinding: AutoCloseable? = null
    @Volatile private var controller: RunLifecycle? = null
    @Volatile private var workflow: () -> WorkflowRunPolicyEngine? = { null }
    private val pendingApprovals=linkedSetOf<String>()
    private val pendingInputs=linkedSetOf<String>()
    private val pendingEvents=linkedSetOf<String>()
    private val pendingEffectReviews=linkedSetOf<String>()
    private var paused = false
    private var pauseRevision = 0
    private var finished=false
    init {
        store.create(request, now())
        publish(store.append(request.runId, ExecutionFact("run:admitted", RunEventType.RUN_ADMITTED, now(), state = RunState.ADMITTED)))
    }

    @Synchronized fun record(event: AgentEvent) {
        if (finished) return
        val fact = fact(event) ?: return
        publish(store.append(request.runId, fact))
    }

    @Synchronized fun start() {
        check(!finished) { "RUN_ALREADY_FINISHED" }
        publish(store.append(request.runId, ExecutionFact("run:started", RunEventType.RUN_STARTED, now(), state = RunState.RUNNING)))
    }

    @Synchronized protected fun bindLifecycle(controller: RunLifecycle, workflow: () -> WorkflowRunPolicyEngine?) {
        check(approvalBinding == null && !finished) { "RECORDER_ALREADY_BOUND_OR_FINISHED" }
        controller.bindExecutionIdentity(request)
        this.controller = controller
        this.workflow = workflow
        approvalBinding=controller.observeApprovals(::approvalChanged)
        pauseBinding=controller.observePause(::pauseChanged)
        workflowBinding=controller.observeWorkflow(::workflowChanged)
        inputBinding=controller.observeUserInput(::inputChanged)
    }

    private fun workflowChanged(change: RunWorkflowChange) {
        synchronized(this) {
            check(!finished) { "RUN_ALREADY_TERMINAL" }
            val success = when (change.type) {
                RunEventType.WORKFLOW_UPDATE_STARTED -> null
                RunEventType.WORKFLOW_UPDATE_FAILED -> false
                else -> true
            }
            publish(store.append(request.runId, ExecutionFact("workflow:${change.id}:${change.type.name}", change.type, now(),
                itemId = ItemId(identity("workflow:${change.id}")), toolName = change.toolName,
                success = success, payloadRef = change.payloadRef, budgetLimit = change.budgetLimit, goalId = change.goalId)))
        }
        // Do not hold one Run's lock while propagating a limit into sibling recorders.
        change.budgetLimit?.let { onBudgetRestricted(request.runId, change.id, it, checkNotNull(change.goalId)) }
    }

    @Synchronized fun restrictBudget(changeId: String, limit: RunBudget, goalId: GoalId) {
        if (finished) return
        val current = store.find(request.runId) ?: error("RUN_NOT_FOUND")
        val effective = current.request.budget.intersect(limit)
        if (current.request.budget != effective || current.request.goalId == null) {
            publish(store.append(request.runId, ExecutionFact("budget:$changeId", RunEventType.BUDGET_RESTRICTED, now(),
                budgetLimit = limit, goalId = goalId)))
        }
        controller?.applyCommittedBudgetLimit(effective)
    }

    fun abort(failure: RuntimeException) { controller?.abort(failure) }

    fun currentWorkflowMode(): RunMode? = workflow()?.mode

    @Synchronized protected fun commitResourceExtension(
        target: RunId, before: RunBudget, after: RunBudget, owner: RunId, capability: String,
    ) {
        if (finished) return
        val current = store.find(request.runId)?.request ?: error("RUN_NOT_FOUND")
        check(current.runId == target) { "BUDGET_TARGET_MISMATCH" }
        check(current.budget == before) { "BUDGET_CHANGED_SINCE_APPROVAL" }
        commitIncrease(current, before.withIncreasedGoalBudget(before, after), owner, capability, "budget-extension")
    }

    @Synchronized protected fun commitGoalIncrease(
        goalId: GoalId, before: RunBudget, after: RunBudget, owner: RunId, capability: String,
    ) {
        if (finished) return
        val current = store.find(request.runId)?.request ?: error("RUN_NOT_FOUND")
        check(current.goalId == goalId) { "GOAL_SCOPE_MISMATCH" }
        val candidate = current.budget.withIncreasedGoalBudget(before, after)
        val next = independentBudget?.let(candidate::intersect) ?: candidate
        commitIncrease(current, next, owner, capability, "budget-increase")
    }

    private fun commitIncrease(current: RunRequest, next: RunBudget, owner: RunId, capability: String, key: String) {
        if (next == current.budget) return
        val fact = ExecutionFact(
            "$key:$capability", RunEventType.BUDGET_INCREASED, now(),
            payloadRef = "nexo-budget://${owner.value}", budgetLimit = next, goalId = current.goalId,
        )
        publish(store.increaseBudget(request.runId, current.budget, fact, owner, capability))
        controller?.applyCommittedBudgetIncrease(next)
    }

    private fun activeState(approvals: Set<String> = pendingApprovals, isPaused: Boolean = paused,
        inputs: Set<String> = pendingInputs, events: Set<String> = pendingEvents,
        reviews: Set<String> = pendingEffectReviews): RunState = when {
        approvals.isNotEmpty() -> RunState.WAITING_AUTH
        isPaused -> RunState.PAUSED
        inputs.isNotEmpty() -> RunState.WAITING_USER
        events.isNotEmpty() -> RunState.WAITING_EVENT
        reviews.isNotEmpty() -> RunState.VERIFYING
        else -> RunState.RUNNING
    }

    @Synchronized private fun eventWaitChanged(event: AgentEvent.AccessibilityWaiting) {
        check(!finished) { "RUN_ALREADY_TERMINAL" }
        val id = "event:accessibility:${event.outage}"
        val requested = event.phase == io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase.WAITING
        val next = pendingEvents.toMutableSet().apply { if (requested) add(id) else remove(id) }
        val errorCode = when (event.phase) {
            io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase.TIMED_OUT -> "EVENT_ACCESSIBILITY_TIMED_OUT"
            io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase.CANCELLED -> "EVENT_ACCESSIBILITY_CANCELLED"
            else -> null
        }
        publish(store.append(request.runId, ExecutionFact(
            key = "$id:${if (requested) "required" else "resolved"}",
            type = if (requested) RunEventType.EVENT_WAIT_REQUIRED else RunEventType.EVENT_WAIT_RESOLVED,
            createdAt = now(),
            itemId = ItemId(identity(id)),
            state = activeState(events = next),
            success = if (requested) null else event.phase == io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase.RESTORED,
            errorCode = errorCode,
            payloadRef = "nexo-event://accessibility-service/${event.outage}",
        )))
        pendingEvents.clear(); pendingEvents.addAll(next)
    }

    @Synchronized private fun inputChanged(change: RunInputChange) {
        check(!finished) { "RUN_ALREADY_TERMINAL" }
        val requested = change.phase == RunInputPhase.REQUESTED
        val next = pendingInputs.toMutableSet().apply { if (requested) add(change.id) else remove(change.id) }
        publish(store.append(request.runId, ExecutionFact("input:${change.id}:${change.phase.name}",
            if (requested) RunEventType.USER_INPUT_REQUIRED else RunEventType.USER_INPUT_RESOLVED, now(),
            itemId = ItemId(identity("input:${change.id}")), state = activeState(inputs = next),
            success = if (requested) null else change.phase == RunInputPhase.ANSWERED,
            errorCode = if (requested || change.phase == RunInputPhase.ANSWERED) null else "INPUT_${change.phase.name}",
            payloadRef = change.payloadRef)))
        pendingInputs.clear(); pendingInputs.addAll(next)
    }

    @Synchronized private fun pauseChanged(isPaused: Boolean) {
        if (finished || paused == isPaused) return
        val revision = pauseRevision + 1
        publish(store.append(request.runId, ExecutionFact(
            "pause:$revision", if (isPaused) RunEventType.RUN_PAUSED else RunEventType.RUN_RESUMED, now(),
            state = activeState(isPaused = isPaused),
        )))
        pauseRevision = revision
        paused = isPaused
    }

    @Synchronized private fun approvalChanged(change: RunApprovalChange) {
        if(finished) return
        val requested=change.phase == RunApprovalPhase.REQUESTED
        val next=pendingApprovals.toMutableSet().apply { if(requested) add(change.id) else remove(change.id) }
        val fact=ExecutionFact("approval:${change.id}:${if(requested) "requested" else "resolved"}",
            if(requested) RunEventType.APPROVAL_REQUIRED else RunEventType.APPROVAL_RESOLVED,now(),
            itemId=ItemId(identity("approval:${change.id}")),
            state=activeState(approvals=next),
            toolName=change.toolName.take(256),success=if(requested) null else change.phase == RunApprovalPhase.APPROVED,
            errorCode=if(requested || change.phase == RunApprovalPhase.APPROVED) null else "APPROVAL_${change.phase.name}")
        publish(store.append(request.runId,fact))
        pendingApprovals.clear();pendingApprovals.addAll(next)
    }

    @Synchronized fun prepareInput(history: List<ConversationMessage>, prompt: String, imageCount: Int) {
        check(!finished) { "RUN_ALREADY_FINISHED" }
        require(imageCount >= 0)
        inputMessages=history+ConversationMessage(role="user",content=prompt)
        omittedInputImages=imageCount
        saveCheckpoint(emptyList(),null)
    }

    @Synchronized fun saveCheckpoint(transcript: List<ConversationMessage>, context: AgentContextSnapshot?) {
        check(!finished) { "RUN_ALREADY_FINISHED" }
        writeCheckpoint(transcript, context, null, null)
    }

    private fun writeCheckpoint(
        transcript: List<ConversationMessage>, context: AgentContextSnapshot?,
        pending: PendingApprovalRequest?, fingerprint: String?,
    ) {
        val run = store.find(request.runId) ?: error("RUN_NOT_FOUND")
        val body = RunCheckpointCodec.encode(
            run.request, inputMessages, omittedInputImages, transcript, context, pending,
            controller?.isOnDeviceOnly == true, workflow(), fingerprint,
        )
        store.saveCheckpoint(request.runId, run.lastSequence, body, now())
    }

    /**
     * Commits a 0-thread `WAITING_FOR_APPROVAL` checkpoint and unbinds active execution listeners
     * WITHOUT marking the run terminal. A later `RunCommand.Approve` / `Reject` resumes or fails it.
     */
    @Synchronized fun suspendForApproval(
        pending: PendingApprovalRequest,
        transcript: List<ConversationMessage>,
        context: AgentContextSnapshot?,
        wireRequest: AgentRuntimeWire.RunRequest? = null,
    ) {
        check(!finished) { "RUN_ALREADY_FINISHED" }
        // A delegated approval can be enqueued against its direct parent before the child is linked.
        check(pending.runId == request.runId || pending.runId == request.parentRunId) { "APPROVAL_RUN_MISMATCH" }
        // Leave the recorder open on storage failure so the owning session can record failure.
        val fingerprint = wireRequest?.takeIf { it.operation == AgentRuntimeWire.OP_DIRECT_MEDIA }?.let {
            check(NexoRunMapper.canonicalRunId(it.runId) == request.runId)
            RunCheckpointCodec.directMediaFingerprint(it)
        }
        writeCheckpoint(transcript, context, pending, fingerprint)
        val commit = store.append(request.runId, ExecutionFact(
            key = "approval:suspended:${pending.approvalId}",
            type = RunEventType.APPROVAL_SUSPENDED,
            createdAt = now(),
            itemId = ItemId(identity("approval:suspended:${pending.approvalId}")),
            state = RunState.WAITING_FOR_APPROVAL,
            toolName = pending.toolName.take(256),
            payloadRef = "nexo-approval://${pending.approvalId}",
        ))
        finished = true
        try { publish(commit) } finally { release() }
    }

    @Synchronized fun finish(result: AgentRuntimeWire.RunResult, cancelled: Boolean, receiptReference: String? = null) {
        if (finished) return
        finished = true
        try {
            if (!cancelled && result.ok && hasPendingEffectReview()) throw EffectReviewPendingException()
            val (state, type) = when {
                cancelled -> RunState.CANCELLED to RunEventType.RUN_CANCELLED
                result.ok -> RunState.SUCCEEDED to RunEventType.RUN_SUCCEEDED
                else -> RunState.FAILED to RunEventType.RUN_FAILED
            }
            val code = if (state == RunState.FAILED) {
                result.failureCode?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) } ?: "RUNTIME_FAILED"
            } else null
            publish(store.append(request.runId, ExecutionFact(
                "run:terminal", type, now(), state = state, errorCode = code, payloadRef = receiptReference,
            )))
        } finally {
            release()
        }
    }

    private fun release() {
        approvalBinding?.close()
        pauseBinding?.close()
        workflowBinding?.close()
        inputBinding?.close()
        onTerminal()
    }

    private fun fact(event: AgentEvent): ExecutionFact? {
        fun make(key: String, type: RunEventType, round: Int? = null, item: String? = null,
            state: RunState? = null, name: String? = null, success: Boolean? = null) = ExecutionFact(
            key, type, now(), round?.let { TurnId(identity("turn:$it")) }, item?.let { ItemId(identity(it)) }, state,
            name?.take(256), success,
        )
        return when (event) {
            is AgentEvent.RunStarted -> make("run:started", RunEventType.RUN_STARTED, state = RunState.RUNNING)
            is AgentEvent.RoundStarted -> make("turn:${event.round}", RunEventType.TURN_STARTED, event.round)
            is AgentEvent.ProviderRequestStarted -> {
                val attempt = (requestAttempts[event.round] ?: 0) + 1
                requestAttempts[event.round] = attempt
                make("request:${event.round}:$attempt", RunEventType.MODEL_REQUEST_STARTED, event.round)
            }
            is AgentEvent.ProviderResponseStarted -> make("response:${event.round}:${requestAttempts[event.round] ?: 0}", RunEventType.MODEL_RESPONSE_STARTED, event.round)
            is AgentEvent.AssistantReceived -> make("assistant:${event.round}", RunEventType.ASSISTANT_ITEM_COMPLETED,
                event.round, "assistant:${event.round}")
            is AgentEvent.ToolStarted -> make("tool:start:${event.round}:${event.toolCallId}", RunEventType.TOOL_ITEM_STARTED,
                event.round, "tool:${event.round}:${event.toolCallId}", name = event.name)
            is AgentEvent.ToolFinished -> {
                val itemKey = "tool:${event.round}:${event.toolCallId}"
                // An executor exception is serialized as TOOL_ERROR by the loop; it
                // does not prove a dispatched write failed without effects.
                val review = (event.effectUnknown || event.failureCode == "TOOL_ERROR") &&
                    NexoToolEffectClassifier.classify(event.name) != EffectClass.READ
                if (review) {
                    pendingEffectReviews.add(itemKey)
                    workflow()?.requireEffectReview()
                } else pendingEffectReviews.remove(itemKey)
                make("tool:finish:${event.round}:${event.toolCallId}", RunEventType.TOOL_ITEM_COMPLETED,
                    event.round, itemKey, state = if (review || pendingEffectReviews.isNotEmpty()) activeState() else null,
                    name = event.name, success = if (review) null else event.success)
                    .copy(payloadRef = event.artifactId?.let { "nexo-artifact://$it" } ?: event.workflowReference,
                        errorCode = event.failureCode)
            }
            is AgentEvent.HostedToolStarted -> make("hosted:start:${event.round}:${event.toolCallId}", RunEventType.TOOL_ITEM_STARTED,
                event.round, "hosted:${event.round}:${event.toolCallId}", name = event.name)
            is AgentEvent.HostedToolFinished -> make("hosted:finish:${event.round}:${event.toolCallId}", RunEventType.TOOL_ITEM_COMPLETED,
                event.round, "hosted:${event.round}:${event.toolCallId}", name = event.name, success = event.success)
            is AgentEvent.ContextCompaction -> {
                val operation=identity("compact:${event.operationId}")
                make("compact:$operation:${event.phase}", RunEventType.CONTEXT_COMPACTED,
                    item = "compact:$operation", success = when(event.phase) {
                        AgentEvent.ContextCompaction.PHASE_COMPLETED -> true
                        AgentEvent.ContextCompaction.PHASE_STARTED -> null
                        else -> false
                    })
            }
            is AgentEvent.AccessibilityWaiting -> {
                eventWaitChanged(event)
                null
            }
            // Per-character output remains in the content/checkpoint store, never the fact ledger.
            else -> null
        }
    }

    private fun identity(value: String): String = NexoExecutionIds.item(request.runId, value)

    private fun publish(commit: io.github.zhh_lgtm.nexo.application.api.ExecutionCommit) {
        // A disconnected observer must not turn a committed effect into a failed operation.
        runCatching { listener.onEvent(commit.event) }.onFailure { failure ->
            AndroidAgentLogger.warn("Execution event listener failed: " + failure.javaClass.simpleName)
        }
    }

    private fun hasPendingEffectReview(): Boolean {
        val persisted = (store as? ExecutionLedger)
            ?.pendingEffectReviewCount(request.runId)
        return persisted?.let { it > 0 } ?: pendingEffectReviews.isNotEmpty()
    }

}

class EffectReviewPendingException : IllegalStateException(
    "外部操作结果未确认，已保留“待核对”记录；禁止自动重放，请在本机核对后显式重新发起。",
)
