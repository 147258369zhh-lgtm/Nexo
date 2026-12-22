package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.run.TaskRuntimeReceipt
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import io.github.mangi.nexo.fork.jobs.JobCancellationHandle
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
import io.github.zhh_lgtm.nexo.kernel.api.JobDomain
import java.util.UUID

/**
 * Coordinates durable schedule materialization and lease-fenced execution.
 *
 * The repository deliberately delegates the actual Agent Runtime call through [AgentTaskRunner].
 * A process that dies after a run starts is failed after lease expiry instead of retried, because a
 * retry cannot prove that the previous attempt produced no external side effects.
 */
class AgentTaskCoordinator(
    private val dao: AgentTaskDao,
    private val runner: AgentTaskRunner,
    private val ownerId: String = UUID.randomUUID().toString(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
    private val leaseDurationMillis: Long = DEFAULT_LEASE_DURATION_MILLIS,
    private val runtimeCanceller: AgentTaskRuntimeCanceller = AgentTaskRuntimeCanceller { },
    private val remoteCanceller: AgentTaskRemoteCanceller = AgentTaskRemoteCanceller { _, _ -> },
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val initialRetryDelayMillis: Long = DEFAULT_INITIAL_RETRY_DELAY_MILLIS,
    private val maxConcurrentRuns: Int = RuntimeLimitsProvider.current().automationMaxConcurrentRuns,
    private val runTimeoutMillis: Long = RuntimeLimitsProvider.current().automationRunTimeoutMinutes.toLong() * 60_000L,
    private val resultStore: TaskReceiptStore? = null,
    private val jobKernel: NexoJobKernel? = null,
    private val diagnostics: TaskSchedulerDiagnostics? = null,
    private val delivery: TaskResultDelivery? = null,
) {
    init {
        require(maxAttempts > 0)
        require(initialRetryDelayMillis > 0)
        require(maxConcurrentRuns > 0)
        require(runTimeoutMillis > 0)
    }

    private val executionMutex = Mutex()

    suspend fun tick(
        maxRuns: Int = DEFAULT_MAX_RUNS_PER_TICK,
        afterClaims: suspend (List<String>) -> Unit = {},
    ): AgentTaskSchedulerTickSummary {
        require(maxRuns > 0)
        return executionMutex.withLock {
            dao.expireA2AWaits(clock())
            val recoveryNow = clock()
            val recovery = recoverStaleExecutions(recoveryNow)
            deliverSafely { deliverPendingAlerts() }
            val reconciledRemoteRuns = recoverA2ADispatchReceipts()
            val materialization = dao.materializeDueSchedules(
                now = clock(),
                runIdFactory = idFactory,
                attentionIdFactory = idFactory,
            )
            var executed = 0
            val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
            supervisorScope {
                val jobs = mutableListOf<Job>()
                val claimed = mutableListOf<String>()
                fun executeOwned(runId: String, block: suspend () -> Unit) {
                    claimed += runId
                    jobs += launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                        try {
                            block()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            failures += failure
                        }
                    }
                    executed++
                }
                dao.reconcileStepDecisions(runner, clock) { run, definition, approval, validUntil ->
                    val now = clock()
                    if (executed >= maxRuns || now >= validUntil) return@reconcileStepDecisions
                    val dispatch = idFactory()
                    if (!dao.claimStepDecision(
                            run, definition, approval, ownerId, dispatch, now,
                            saturatingAdd(now, leaseDurationMillis), maxConcurrentRuns,
                        )) return@reconcileStepDecisions
                    executeOwned(run.id) {
                        settleOnCancellation(run.id, dispatch) {
                            executeRunning(run.id, dispatch, "approved:$approval")
                        }
                    }
                }
                while (executed < maxRuns) {
                    val now = clock()
                    val claim = dao.claimNextQueued(
                        owner = ownerId,
                        now = now,
                        leaseExpiresAt = saturatingAdd(now, leaseDurationMillis),
                        maxConcurrentRuns = maxConcurrentRuns,
                    ) ?: break
                    executeOwned(claim.runId) { executeClaimed(claim) }
                }
                // Rearm after the claims are durable, before waiting for any runner to return.
                afterClaims(claimed)
                jobs.forEach { it.start() }
                jobs.forEach { it.join() }
            }
            failures.firstOrNull()?.let { throw it }
            diagnostics?.taskTick(
                executedRuns = executed,
                queuedRuns = materialization.queuedRuns,
            )
            AgentTaskSchedulerTickSummary(
                recovery.copy(resumedRemoteRuns = recovery.resumedRemoteRuns + reconciledRemoteRuns),
                materialization, executed,
            )
        }
    }

    private suspend fun recoverA2ADispatchReceipts(): Int {
        var reconciled = 0
        for (run in dao.recoverableA2ADispatches(clock())) {
            val receipt = try {
                withTimeoutOrNull(RESULT_RECONCILE_TIMEOUT_MILLIS) { runner.readA2ADispatchReceipt(run) }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } catch (_: Exception) {
                null
            } ?: continue
            // A concurrent cancellation/review decision always wins the compare-and-set.
            if (dao.recoverA2ADispatchReceipt(run, receipt, clock())) reconciled++
        }
        return reconciled
    }

    private suspend fun recoverStaleExecutions(now: Long): AgentTaskLeaseRecoverySummary {
        jobKernel?.let { kernel ->
            mirrorKernel("recover") {
                kernel.recoverStaleLeases(JobDomain.SCHEDULED_TASK)
                true
            }
        }
        if (resultStore == null) return dao.recoverExpiredLeases(now)
        var recovered = 0
        val checked = mutableSetOf<AgentTaskStaleExecutionRow>()
        val staleRows = dao.staleExecutions(now)
        val activeIds = queryActiveRuntimeIds(staleRows)
        staleRows.forEach { stale ->
            val runtimeRunId = stale.localRunId
            if (stale.state != AgentTaskState.RUNNING || runtimeRunId.isNullOrBlank() ||
                stale.runKind !in TASK_RECEIPT_KINDS ||
                stale.workflowCheckpointJson.trim() != "{}" || !stale.a2aTaskId.isNullOrBlank() || !stale.a2aMessageId.isNullOrBlank()) {
                checked += stale
                return@forEach
            }
            when (val receipt = readTerminalReceipt(stale.runId, stale.definitionId, runtimeRunId)) {
                ReceiptRead.Invalid -> checked += stale
                ReceiptRead.Absent -> {
                    if (stale.receiptRecheck && activeIds != null && runtimeRunId !in activeIds) checked += stale
                    else deferReceiptRead(stale.runId, stale.definitionId, runtimeRunId, now, runtimeActive = activeIds?.contains(runtimeRunId) == true)
                }
                ReceiptRead.Unavailable -> deferReceiptRead(stale.runId, stale.definitionId, runtimeRunId, now, runtimeActive = activeIds?.contains(runtimeRunId) == true)
                is ReceiptRead.Found -> {
                    val outcome = commitTerminalReceipt(stale.runId, stale.definitionId, receipt.result, now) ?: return@forEach
                    recovered++
                    acknowledgeCommitted(outcome)
                }
            }
        }
        return dao.recoverExpiredLeases(now, checked).copy(recoveredReceiptRuns = recovered)
    }

    private sealed interface ReceiptRead {
        data class Found(val result: TaskRuntimeReceipt) : ReceiptRead
        data object Absent : ReceiptRead
        data object Invalid : ReceiptRead
        data object Unavailable : ReceiptRead
    }

    private suspend fun queryActiveRuntimeIds(rows: List<AgentTaskStaleExecutionRow>): Set<String>? {
        if (rows.none { it.state == AgentTaskState.RUNNING && it.runKind in TASK_RECEIPT_KINDS && !it.localRunId.isNullOrBlank() }) return emptySet()
        return try {
            withTimeoutOrNull(RESULT_RECONCILE_TIMEOUT_MILLIS) { runner.activeRuntimeIds() }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: Exception) { null }
    }

    private suspend fun deferReceiptRead(runId: String, definitionId: String, runtimeRunId: String, now: Long, owner: String? = null,
        runtimeActive: Boolean = false) = dao.deferReceiptRead(runId, definitionId, runtimeRunId, now,
        saturatingAdd(now, RECEIPT_RECHECK_DELAY_MILLIS), owner, runtimeActive)

    private suspend fun readTerminalReceipt(runId: String, definitionId: String, runtimeRunId: String): ReceiptRead {
        val store = resultStore ?: return ReceiptRead.Absent
        return withTimeoutOrNull(RESULT_RECONCILE_TIMEOUT_MILLIS) {
            try {
                val local = withContext(Dispatchers.IO) { store.read(runtimeRunId, taskRunId = runId) }
                val result = local ?: runner.readTerminalResult(runtimeRunId, definitionId)
                if (result == null) return@withTimeoutOrNull ReceiptRead.Absent
                if (!result.isTerminalTaskReceipt(runtimeRunId)) return@withTimeoutOrNull ReceiptRead.Invalid
                if (local == null) withContext(Dispatchers.IO) { store.save(runId, result) }
                ReceiptRead.Found(result)
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                ReceiptRead.Unavailable
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ReceiptRead.Unavailable
            }
        } ?: ReceiptRead.Unavailable
    }

    private suspend fun commitTerminalReceipt(
        runId: String, definitionId: String, receipt: TaskRuntimeReceipt, now: Long, owner: String? = null,
    ): AgentTaskExecutionResult? {
        val errorCode = receipt.failureCode?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,79}")) }
            ?: "RUNTIME_FAILED_RECOVERED"
        val errorMessage = receipt.error.orEmpty().ifBlank { "Agent Runtime returned no result" }
        if (!dao.recoverReceipt(runId, definitionId, receipt.ok, receipt.runId, receipt.content, errorCode, errorMessage, now, owner)) {
            return null
        }
        val outcome = if (receipt.ok) AgentTaskExecutionResult.Succeeded(receipt.runId, receipt.content, receipt.runId)
        else AgentTaskExecutionResult.Failed(errorCode, errorMessage, runtimeResultId = receipt.runId)
        // Restart recovery has already fenced stale jobs. Only settle our own live attempt here.
        if (owner != null) syncTaskKernelOutcome(runId, outcome)
        deliverSafely {
            when (outcome) {
                is AgentTaskExecutionResult.Succeeded -> onSucceeded(runId, receipt.runId, outcome)
                is AgentTaskExecutionResult.Failed -> onFailed(runId, receipt.runId, errorCode, errorMessage, false)
                else -> Unit
            }
        }
        return outcome
    }

    private suspend fun acknowledgeCommitted(outcome: AgentTaskExecutionResult) {
        try {
            withTimeoutOrNull(RESULT_RECONCILE_TIMEOUT_MILLIS) { runner.acknowledge(outcome) }
        } catch (timeout: TimeoutCancellationException) {
            // An internal Runtime deadline does not cancel the scheduler's remaining work.
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The task and its receipt are already durable. Keep the Runtime outbox on failure.
        }
    }

    suspend fun cancelRun(runId: String): Boolean {
        val run = dao.run(runId)
        if (run?.state == AgentTaskState.A2A_REVIEW) return dao.cancelA2AReview(runId, clock())
        if (run?.state == AgentTaskState.FAILED) return dao.resolveRunAttentionRows(runId, clock()) > 0
        val runtimeRunId = run?.localRunId
        val binding = run?.a2aBinding()
        if (!dao.cancel(runId, clock())) return false
        deliverSafely { onSkipped(runId) }
        runCatching { jobKernel?.cancelTree(taskJobId(runId), reason = "task_canceled") }
        activeExecutions[runId]?.cancel(CancellationException("任务已取消"))
        if (!runtimeRunId.isNullOrBlank()) {
            try {
                runtimeCanceller.cancel(runtimeRunId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The durable cancel fence is already committed. Runtime cancellation is best effort.
            }
        }
        val agentId = binding?.agentId
        val remoteTaskId = binding?.taskId
        if (agentId != null && remoteTaskId != null) {
            try {
                remoteCanceller.cancel(agentId, remoteTaskId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Remote cancellation is best effort; the local run stays CANCELED either way.
            }
        }
        return true
    }

    suspend fun recordA2AReviewDecision(runId: String, decision: String): Boolean =
        if (decision == "CANCELED") dao.cancelA2AReview(runId, clock()) else dao.recordA2AReviewDecision(runId, decision, clock())

    /**
     * Resumes a run that requested user input or authorization. [continuationInput] is passed to the
     * Agent Runtime only and is never written into event payloads.
     */
    suspend fun resumeWaiting(
        runId: String, continuationInput: String, afterClaim: suspend () -> Unit = {},
    ): Boolean {
        val now = clock()
        val leaseExpiresAt = saturatingAdd(now, leaseDurationMillis)
        val runtimeRunId = idFactory()
        return settleOnCancellation(runId, runtimeRunId) {
            val approvalId = continuationInput.trim().takeIf { it.startsWith("approved:auto-appr-") }
                ?.removePrefix("approved:")
            if (!dao.resumeWaiting(runId, ownerId, runtimeRunId, now, leaseExpiresAt, approvalId)) {
                return@settleOnCancellation false
            }
            afterClaim()
            executeRunning(runId, runtimeRunId, continuationInput)
        }
    }

    /** Runs an explicitly accepted missed schedule, or dismisses it without running. */
    suspend fun resolveMissedRun(runId: String, runNow: Boolean): Boolean {
        if (!runNow) return cancelRun(runId)
        val run = dao.run(runId) ?: return false
        if (run.state != AgentTaskState.WAITING_INPUT) return false
        return resumeWaiting(runId, continuationInput = "")
    }

    /** Persist acceptance of a missed run before WorkManager claims it. */
    suspend fun queueMissedRun(runId: String): Boolean = dao.queueMissedRun(runId, clock())

    private suspend fun executeClaimed(claim: AgentTaskClaim): Boolean {
        val runtimeRunId = idFactory()
        return settleOnCancellation(claim.runId, runtimeRunId) { startClaimed(claim, runtimeRunId) }
    }

    private suspend fun startClaimed(claim: AgentTaskClaim, runtimeRunId: String): Boolean {
        val now = clock()
        if (!dao.markRunning(
                runId = claim.runId,
                owner = ownerId,
                localRunId = runtimeRunId,
                now = now,
                leaseExpiresAt = saturatingAdd(now, leaseDurationMillis),
            )
        ) {
            dao.fail(
                runId = claim.runId,
                owner = ownerId,
                code = "CLAIM_LOST",
                message = "任务租约在开始执行前失效",
                now = clock(),
            )
            return false
        }
        // Persisted queue entry -> first RUNNING transition, not scheduled time -> model start.
        diagnostics?.claimed(runtimeRunId, claim.firstQueuedAt?.takeIf { it in 0..now }?.let { now - it })
        return executeRunning(claim.runId, runtimeRunId, continuationInput = null)
    }

    private suspend fun executeRunning(
        runId: String,
        runtimeRunId: String,
        continuationInput: String?,
    ): Boolean {
        val run = dao.run(runId) ?: return false
        val definition = dao.definition(run.definitionId) ?: run {
            if (dao.fail(
                    runId = runId,
                    owner = ownerId,
                    code = "DEFINITION_MISSING",
                    message = "定时任务定义不存在",
                    now = clock(),
                )
            ) {
                deliverSafely { onFailed(runId, runtimeRunId, "DEFINITION_MISSING", "定时任务定义不存在", retryQueued = false) }
            }
            return false
        }
        val checkpoint = runCatching {
            WorkflowCheckpoint.parse(run.workflowCheckpointJson)
        }.getOrElse {
            if (dao.fail(
                    runId = runId,
                    owner = ownerId,
                    code = "WORKFLOW_CHECKPOINT_INVALID",
                    message = "工作流断点损坏，未自动重放",
                    now = clock(),
                )
            ) {
                deliverSafely { onFailed(runId, runtimeRunId, "WORKFLOW_CHECKPOINT_INVALID", "工作流断点损坏，未自动重放", retryQueued = false) }
            }
            return false
        }
        val definitionFingerprint = definition.workflowFingerprint()
        if (checkpoint.definitionFingerprint == null && !checkpoint.isPristine) {
            if (dao.fail(
                    runId = runId,
                    owner = ownerId,
                    code = "WORKFLOW_CHECKPOINT_UNBOUND",
                    message = "旧断点缺少定义绑定，未自动继续",
                    now = clock(),
                )
            ) {
                deliverSafely { onFailed(runId, runtimeRunId, "WORKFLOW_CHECKPOINT_UNBOUND", "旧断点缺少定义绑定，未自动继续", retryQueued = false) }
            }
            return false
        }
        if (!checkpoint.matchesDefinition(definitionFingerprint)) {
            if (dao.fail(
                    runId = runId,
                    owner = ownerId,
                    code = "WORKFLOW_DEFINITION_CHANGED",
                    message = "工作流定义已变更，旧断点不继续执行",
                    now = clock(),
                )
            ) {
                deliverSafely { onFailed(runId, runtimeRunId, "WORKFLOW_DEFINITION_CHANGED", "工作流定义已变更，旧断点不继续执行", retryQueued = false) }
            }
            return false
        }
        val request = AgentTaskExecutionRequest(
            taskRunId = run.id,
            runtimeRunId = runtimeRunId,
            definitionId = definition.id,
            kind = definition.runKind,
            targetId = definition.targetId,
            prompt = definition.promptTemplate,
            participantConfigJson = definition.participantConfigJson,
            policyJson = definition.policyJson,
            scheduledFor = run.scheduledFor,
            attempt = run.attempt,
            continuationInput = continuationInput,
            executionOwner = ownerId,
            runStartedAt = run.startedAt,
            workflowCheckpoint = checkpoint.copy(definitionFingerprint = definitionFingerprint),
            conditionMatchDeadline = (run.scheduleId != null || run.idempotencyKey.startsWith("and:") ||
                run.idempotencyKey.startsWith("event:")).takeIf { it }?.let {
                    saturatingAdd(dao.missedRunQueuedAt(run.id) ?: run.createdAt, MATCH_WINDOW)
                },
            definitionTitle = definition.title,
            idempotencyKey = run.idempotencyKey,
            memo = definition.memo,
        )

        registerTaskKernelJob(run.id, definition.id, runtimeRunId)
        return executeWithDeadline(request) { result -> commitExecutionResult(run, request, result) }
    }

    private suspend fun commitExecutionResult(
        run: AgentTaskRunEntity, request: AgentTaskExecutionRequest, reported: AgentTaskExecutionResult,
    ): Boolean {
        val runId = request.taskRunId
        val runtimeRunId = request.runtimeRunId
        val now = clock()
        val result = if (reported is AgentTaskExecutionResult.Deferred && now - run.createdAt >= 86_400_000L) {
            AgentTaskExecutionResult.Failed("CONDITION_EXPIRED", "等待设备条件超过 24 小时，本次未执行")
        } else reported
        val committed = when (result) {
            is AgentTaskExecutionResult.Deferred -> {
                val ceiling = saturatingAdd(now, MAX_DEFERRED_DELAY_MILLIS)
                val until = result.wakeAtEpochMillis?.let { deadline ->
                    val earliest = if (now == Long.MAX_VALUE) now else now + 1L
                    deadline.coerceIn(earliest, maxOf(earliest, ceiling))
                }
                    ?: saturatingAdd(
                        now,
                        result.delayMillis.coerceIn(MIN_CONDITION_POLL_MILLIS, MAX_DEFERRED_DELAY_MILLIS),
                    )
                dao.defer(runId, ownerId, until, now, result.reason)
            }
            is AgentTaskExecutionResult.WaitingRemote -> dao.waitForRemote(
                runId = runId,
                owner = ownerId,
                runtimeRunId = runtimeRunId,
                nextPollAt = saturatingAdd(
                    now,
                    result.delayMillis.coerceIn(MIN_REMOTE_POLL_DELAY_MILLIS, MAX_REMOTE_POLL_DELAY_MILLIS),
                ),
                status = result.status,
                now = now,
            )
            is AgentTaskExecutionResult.Succeeded -> dao.complete(
                runId = runId,
                owner = ownerId,
                resultRef = result.resultRef,
                now = now,
                output = result.output,
            )
            is AgentTaskExecutionResult.Failed -> {
                if (result.code == RUNTIME_RESULT_UNCONFIRMED && result.runtimeResultId == null && !result.retryable &&
                    (request.kind == AgentTaskRunKind.CHAT || request.kind == AgentTaskRunKind.MAINTENANCE)) {
                    // The Runtime outbox may have committed since the runner's read (e.g. Binder
                    // died after dispatch). Reconcile this exact attempt before terminal failure;
                    // never submit a new Runtime request for an ambiguous delivery.
                    return settleInterruptedRun(runId, runtimeRunId, result.code, result.message) != Interruption.LOST_OWNERSHIP
                }
                diagnostics?.taskFailure(result.code)
                if (result.code == "A2A_DISPATCH_UNKNOWN") {
                    return dao.markA2AReview(runId, ownerId, runtimeRunId, result.code, result.message, now)
                }
                val failed = dao.fail(
                    runId = runId,
                    owner = ownerId,
                    code = result.code,
                    message = result.message,
                    now = now,
                )
                if (failed) {
                    val retryQueued = scheduleRetryAfterFailure(runId, runtimeRunId, result.retryable, now)
                    deliverSafely { onFailed(runId, runtimeRunId, result.code, result.message, retryQueued) }
                }
                failed
            }
            is AgentTaskExecutionResult.InputRequired -> dao.waitForAttention(
                runId = runId,
                owner = ownerId,
                state = AgentTaskState.WAITING_INPUT,
                attentionKind = AgentTaskAttentionKind.INPUT_REQUIRED,
                attentionId = idFactory(),
                title = "任务需要输入",
                body = result.prompt,
                now = now,
            )
            is AgentTaskExecutionResult.AuthRequired -> dao.waitForAttention(
                runId = runId,
                owner = ownerId,
                state = AgentTaskState.WAITING_AUTH,
                attentionKind = AgentTaskAttentionKind.AUTH_REQUIRED,
                attentionId = idFactory(),
                title = "任务需要授权",
                body = result.reason,
                now = now,
            )
        }
        if (committed) {
            syncTaskKernelOutcome(runId, result)
            if (result is AgentTaskExecutionResult.Succeeded) {
                deliverSafely { onSucceeded(runId, runtimeRunId, result) }
            }
            acknowledgeCommitted(result)
            if (result is AgentTaskExecutionResult.AuthRequired) {
                result.approvalId?.let { runner.onApprovalWaiting(runId, it) }
            }
        }
        return committed
    }

    private suspend fun deliverSafely(block: suspend TaskResultDelivery.() -> Unit) {
        val target = delivery ?: return
        try {
            target.block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            diagnostics?.taskFailure("TASK_DELIVERY_FAILED")
            android.util.Log.e("AgentTasks", "Task delivery failed", failure)
        }
    }

    // AgentTaskDao owns dispatch and receipts. A kernel mirror failure must never replay an effect.
    private suspend fun mirrorKernel(action: String, block: suspend () -> Boolean) {
        try {
            if (!block()) android.util.Log.w("AgentTasks", "Kernel $action declined")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            android.util.Log.w("AgentTasks", "Kernel $action failed: "+failure.javaClass.simpleName)
        }
    }

    private suspend fun registerTaskKernelJob(runId: String, definitionId: String, runtimeRunId: String) {
        val kernel = jobKernel ?: return
        val jobId = taskJobId(runId)
        mirrorKernel("register") {
            kernel.enqueueJob(
                jobId = jobId,
                domain = JobDomain.SCHEDULED_TASK,
                subjectId = definitionId,
                idempotencyKey = jobId,
                metadataJson = """{"runId":"$runId","definitionId":"$definitionId"}""",
            )
            kernel.startLeasedJob(
                jobId = jobId,
                leaseDurationMs = leaseDurationMillis,
                handle = JobCancellationHandle(runtimeRunId = runtimeRunId),
            )
        }
    }

    private suspend fun syncTaskKernelOutcome(runId: String, result: AgentTaskExecutionResult) {
        val kernel = jobKernel ?: return
        val jobId = taskJobId(runId)
        mirrorKernel("settle") {
            when (result) {
                is AgentTaskExecutionResult.Succeeded -> kernel.markSucceeded(jobId)
                is AgentTaskExecutionResult.Failed -> kernel.markFailed(jobId, result.code, result.message)
                is AgentTaskExecutionResult.Deferred,
                is AgentTaskExecutionResult.WaitingRemote,
                is AgentTaskExecutionResult.InputRequired,
                is AgentTaskExecutionResult.AuthRequired,
                -> kernel.markWaiting(jobId)
            }
        }
    }

    private suspend fun executeWithDeadline(
        request: AgentTaskExecutionRequest, commit: suspend (AgentTaskExecutionResult) -> Boolean,
    ): Boolean = supervisorScope {
        val runId = request.taskRunId
        val runtimeRunId = request.runtimeRunId
        val execution = async(Dispatchers.IO) {
            try {
                runWithLeaseHeartbeat(dao, runId, ownerId, clock, leaseDurationMillis) {
                    val job = kotlinx.coroutines.currentCoroutineContext()[Job]!!
                    check(activeExecutions.putIfAbsent(runId, job) == null) { "任务已有执行所有者" }
                    try {
                        val current = dao.run(runId)
                        if (current?.state != AgentTaskState.RUNNING || current.localRunId != runtimeRunId ||
                            dao.lease(runId)?.let { it.owner == ownerId && it.expiresAt > clock() } != true) {
                            throw CancellationException("任务已停止或失去租约")
                        }
                        runner.execute(request)
                    } finally { activeExecutions.remove(runId, job) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AgentTaskExecutionResult.Failed("RUNNER_EXCEPTION", "Agent runner failed (${error.javaClass.simpleName})")
            }
        }
        val completed = try {
            withTimeoutOrNull(runTimeoutMillis) { execution.await() }
        } catch (cancelled: CancellationException) {
            // The owner can settle while the runner's cancellation cleanup is still in progress.
            settleOnCancellation(runId, runtimeRunId) { throw cancelled }
        }
        if (completed != null) {
            return@supervisorScope try {
                commit(completed)
            } catch (failure: SQLiteException) {
                // The runner is done, but the terminal transaction may have rolled back.
                // Give its durable receipt one chance before leaving recovery to lease expiry.
                recoverAfterTerminalCommitFailure(request, completed, failure)
            }
        }
        execution.cancel()
        when (settleInterruptedRun(runId, runtimeRunId, "RUN_TIMEOUT",
            "本次运行超过 ${runTimeoutMillis / 1000L} 秒，结果未确认；未自动重放")) {
            Interruption.SETTLED, Interruption.DEFERRED -> { cancelTimedOutRuntime(runtimeRunId); true }
            Interruption.RECONCILED -> true
            Interruption.LOST_OWNERSHIP -> false
        }
    }

    private suspend fun recoverAfterTerminalCommitFailure(
        request: AgentTaskExecutionRequest,
        result: AgentTaskExecutionResult,
        failure: SQLiteException,
    ): Boolean {
        val runtimeRunId = request.runtimeRunId
        val expectedOk = when (result) {
            is AgentTaskExecutionResult.Succeeded ->
                if (result.runtimeResultId == runtimeRunId && result.resultRef == runtimeRunId) true else throw failure
            is AgentTaskExecutionResult.Failed ->
                if (result.runtimeResultId == runtimeRunId && !result.retryable) false else throw failure
            else -> throw failure
        }
        val store = resultStore ?: throw failure
        val recovered = try {
            val receipt = withTimeoutOrNull(RESULT_RECONCILE_TIMEOUT_MILLIS) {
                withContext(Dispatchers.IO) { store.read(runtimeRunId, taskRunId = request.taskRunId) }
            }?.takeIf { it.ok == expectedOk && it.isTerminalTaskReceipt(runtimeRunId) }
            receipt?.let { commitTerminalReceipt(request.taskRunId, request.definitionId, it, clock(), ownerId) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (recoveryFailure: Exception) {
            failure.addSuppressed(recoveryFailure)
            throw failure
        } ?: throw failure
        acknowledgeCommitted(recovered)
        return true
    }

    private suspend fun <T> settleOnCancellation(runId: String, runtimeRunId: String, block: suspend () -> T): T =
        try {
            block()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                try {
                    val outcome = settleInterruptedRun(runId, runtimeRunId, "RUN_INTERRUPTED", "本次运行已中断，结果未确认；未自动重放")
                    if (outcome == Interruption.SETTLED || outcome == Interruption.DEFERRED) {
                        cancelTimedOutRuntime(runtimeRunId)
                    }
                } catch (_: Exception) {
                    // Leave the lease and unacknowledged result for restart recovery if this transaction fails.
                }
            }
            throw cancelled
        }

    private enum class Interruption { RECONCILED, SETTLED, DEFERRED, LOST_OWNERSHIP }

    private suspend fun settleInterruptedRun(runId: String, runtimeRunId: String, code: String, message: String): Interruption {
        val run = dao.run(runId) ?: return Interruption.LOST_OWNERSHIP
        if (run.state != AgentTaskState.RUNNING || run.localRunId != runtimeRunId ||
            dao.lease(runId)?.let { it.owner == ownerId && it.expiresAt > clock() } != true) return Interruption.LOST_OWNERSHIP
        if (run.workflowCheckpointJson.trim() == "{}" && run.a2aTaskId.isNullOrBlank() && run.a2aMessageId.isNullOrBlank() &&
            dao.definition(run.definitionId)?.runKind in TASK_RECEIPT_KINDS) {
            when (val receipt = readTerminalReceipt(runId, run.definitionId, runtimeRunId)) {
                ReceiptRead.Invalid -> Unit
                ReceiptRead.Absent -> if (code == RUNTIME_RESULT_UNCONFIRMED && resultStore != null) {
                    return if (deferReceiptRead(runId, run.definitionId, runtimeRunId, clock(), ownerId))
                        Interruption.DEFERRED else Interruption.LOST_OWNERSHIP
                }
                ReceiptRead.Unavailable -> return if (deferReceiptRead(runId, run.definitionId, runtimeRunId, clock(), ownerId))
                    Interruption.DEFERRED else Interruption.LOST_OWNERSHIP
                is ReceiptRead.Found -> {
                    val outcome = commitTerminalReceipt(runId, run.definitionId, receipt.result, clock(), ownerId)
                        ?: return Interruption.LOST_OWNERSHIP
                    acknowledgeCommitted(outcome)
                    return Interruption.RECONCILED
                }
            }
        }
        if (!dao.failInterruptedExecution(runId, ownerId, runtimeRunId, code, message, clock())) {
            return Interruption.LOST_OWNERSHIP
        }
        jobKernel?.let { kernel ->
            mirrorKernel("interrupted") {
                val committed = dao.run(runId)
                if (committed == null || committed.localRunId != runtimeRunId) return@mirrorKernel false
                // A remote dispatch under manual review has no confirmed terminal result.
                committed.state == AgentTaskState.A2A_REVIEW ||
                    (committed.state == AgentTaskState.FAILED && kernel.markFailed(taskJobId(runId), code, message))
            }
        }
        diagnostics?.taskFailure(code)
        deliverSafely { onInterrupted(runId, runtimeRunId, code, message) }
        return Interruption.SETTLED
    }

    /** @return true 表示已排队下一次重试（本次失败不告警）；false 表示最终失败。 */
    private suspend fun scheduleRetryAfterFailure(
        runId: String,
        runtimeRunId: String,
        retryable: Boolean,
        now: Long,
    ): Boolean {
        if (!retryable) return false
        // The runner may have committed a dispatch intent or advanced its cursor after we read the run.
        val failedRun = dao.run(runId) ?: return false
        if (failedRun.state != AgentTaskState.FAILED || failedRun.localRunId != runtimeRunId ||
            failedRun.a2aMessageId != null || failedRun.a2aTaskId != null) return false
        val isScheduledOrEventRun = failedRun.scheduleId != null ||
            failedRun.idempotencyKey.startsWith("event:") ||
            failedRun.idempotencyKey.startsWith("and:")
        if (!isScheduledOrEventRun) return false
        // Allow bounded transient retries for all scheduled & event-triggered runs as long as
        // no workflow step is mid-flight with unconfirmed side effects.
        val checkpoint = runCatching { WorkflowCheckpoint.parse(failedRun.workflowCheckpointJson) }.getOrNull()
        if (checkpoint == null || checkpoint.stepStarted || checkpoint.pendingApprovalId != null) return false
        if (failedRun.attempt >= maxAttempts) {
            dao.pauseSchedulesAfterRetryExhaustion(
                definitionId = failedRun.definitionId,
                runId = failedRun.id,
                maxAttempts = maxAttempts,
                now = now,
                attentionId = idFactory(),
            )
            return false
        }
        val exponent = (failedRun.attempt - 1).coerceIn(0, MAX_RETRY_EXPONENT)
        val multiplier = 1L shl exponent
        val delayMillis = saturatingMultiply(initialRetryDelayMillis, multiplier)
        val retryAt = saturatingAdd(now, delayMillis)
        val nextAttempt = failedRun.attempt + 1
        return dao.queueRetryIfScheduleActive(
            retry = failedRun.copy(
                id = idFactory(),
                scheduledFor = retryAt,
                attempt = nextAttempt,
                idempotencyKey = "${failedRun.idempotencyKey}:retry:$nextAttempt",
                state = AgentTaskState.QUEUED,
                localRunId = null,
                resultRef = null,
                errorCode = null,
                errorMessage = null,
                createdAt = now,
                startedAt = null,
                finishedAt = null,
                updatedAt = now,
                deliveryState = "NONE",
                notified = false,
            ),
            now = now,
        )
    }

    private suspend fun <T> runWithLeaseHeartbeat(
        dao: AgentTaskDao,
        runId: String,
        ownerId: String,
        clock: () -> Long,
        leaseDurationMillis: Long,
        block: suspend () -> T,
    ): T = coroutineScope {
        val execution = coroutineContext[Job]!!
        val heartbeatInterval = (leaseDurationMillis / 3L).coerceAtLeast(1L)
        val heartbeat = launch(Dispatchers.IO) {
            while (isActive) {
                delay(heartbeatInterval)
                val now = clock()
                val renewed = dao.renewLease(
                    runId = runId,
                    owner = ownerId,
                    now = now,
                    leaseExpiresAt = saturatingAdd(now, leaseDurationMillis),
                )
                if (!renewed) {
                    execution.cancel(CancellationException("任务执行租约已失效"))
                    return@launch
                }
                jobKernel?.let { kernel ->
                    mirrorKernel("renew") {
                        kernel.store.renewLease(taskJobId(runId), kernel.ownerId, now, leaseDurationMillis)
                    }
                }
            }
        }
        try {
            block()
        } finally {
            heartbeat.cancelAndJoin()
        }
    }

    /** A timed-out run is failed closed; the Runtime cancel is best effort after the durable fence. */
    private suspend fun cancelTimedOutRuntime(runtimeRunId: String) {
        try {
            withTimeoutOrNull(RUNTIME_CANCEL_TIMEOUT_MILLIS) {
                runtimeCanceller.cancel(runtimeRunId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The lease-bound failure below is authoritative even when Runtime cancellation fails.
        }
    }

    private fun saturatingAdd(left: Long, right: Long): Long =
        if (right > 0 && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private fun saturatingMultiply(left: Long, right: Long): Long = when {
        left <= 0L || right <= 0L -> 0L
        left > Long.MAX_VALUE / right -> Long.MAX_VALUE
        else -> left * right
    }

    companion object {
        private val activeExecutions = java.util.concurrent.ConcurrentHashMap<String, Job>()
        private val TASK_RECEIPT_KINDS = setOf(AgentTaskRunKind.CHAT, AgentTaskRunKind.MAINTENANCE)
        const val DEFAULT_LEASE_DURATION_MILLIS: Long = 10L * 60L * 1_000L
        const val DEFAULT_MAX_RUNS_PER_TICK: Int = 1
        const val DEFAULT_MAX_ATTEMPTS: Int = 3
        const val DEFAULT_INITIAL_RETRY_DELAY_MILLIS: Long = 30L * 1_000L
        const val MATCH_WINDOW = 5L * 60_000
        const val DEFAULT_MAX_CONCURRENT_RUNS: Int = DEFAULT_TASK_CONCURRENCY
        /** Leave persistence headroom before WorkManager's ten-minute worker limit. */
        const val DEFAULT_RUN_TIMEOUT_MILLIS: Long = 9L * 60L * 1_000L + 30_000L
        private const val RESULT_RECONCILE_TIMEOUT_MILLIS: Long = 2_000L
        private const val RECEIPT_RECHECK_DELAY_MILLIS = 60_000L
        private const val RUNTIME_CANCEL_TIMEOUT_MILLIS: Long = 5_000L
        const val MIN_REMOTE_POLL_DELAY_MILLIS: Long = 15L * 1_000L
        const val MAX_REMOTE_POLL_DELAY_MILLIS: Long = 60L * 60L * 1_000L
        fun taskJobId(runId: String): String = "task:$runId"
        private const val MAX_RETRY_EXPONENT = 10
        private const val MIN_CONDITION_POLL_MILLIS: Long = 60L * 1_000L
        private const val MAX_DEFERRED_DELAY_MILLIS: Long = 15L * 60L * 1_000L
    }
}
