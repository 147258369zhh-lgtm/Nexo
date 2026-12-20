package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.coroutineScope

/** Keeps resumed runs alive when the task-center page leaves composition. */
class TaskResumption(
    private val tasks: (Context) -> AgentTaskDao,
    private val scheduler: () -> TaskWorkScheduler,
    private val coordinatorFor: (Context) -> AgentTaskCoordinator,
    private val diagnostics: TaskSchedulerDiagnostics,
    private val logger: AgentLogger,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resumingRuns = ConcurrentHashMap.newKeySet<String>()

    suspend fun deliverDecision(context: Context, item: PendingApprovalItem, now: Long): Boolean {
        if (item.origin != PolicyOrigin.AUTOMATION_TASK || !item.approvalId.startsWith("auto-appr-")) return false
        val dao = tasks(context)
        return when (item.status) {
            PendingApprovalStatus.REJECTED -> dao.cancelWaitingApproval(item.runId, item.approvalId, now)
            PendingApprovalStatus.APPROVED_ONCE, PendingApprovalStatus.APPROVED_RUN -> {
                val run = dao.run(item.runId) ?: return false
                if (!run.canResumeApproval(item, now)) return false
                // The Worker owns the execution and can recover after the inbox process exits.
                val operation = scheduler().dispatchReady(context, "decision-${item.approvalId}")
                runInterruptible(Dispatchers.IO) { operation.result.get(5, java.util.concurrent.TimeUnit.SECONDS) }
                true
            }
            else -> false
        }
    }

    fun resumeWaiting(context: Context, runId: String, continuationInput: String): Boolean {
        if (continuationInput.isBlank() || continuationInput.trim().startsWith("approved:auto-appr-") ||
            !resumingRuns.add(runId)) return false
        val appContext = context.applicationContext
        scope.launch {
            try {
                val coordinator = coordinatorFor(appContext)
                coroutineScope {
                    coordinator.resumeWaiting(runId, continuationInput.trim()) {
                        launch {
                            try {
                                scheduler().refreshNextDeadline(appContext)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                logger.warn("Task resume deadline refresh failed: type=${failure.safeLogType()}")
                            }
                        }
                    }
                }
                scheduler().refreshNextDeadline(appContext)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                diagnostics.taskFailure(failure.safeLogType())
                logger.warn(
                    "Scheduled task resume failed: type=${failure.safeLogType()}",
                )
            } finally {
                resumingRuns.remove(runId)
            }
        }
        return true
    }
}

internal fun AgentTaskRunEntity.canResumeApproval(item: PendingApprovalItem, now: Long): Boolean {
    if (state != AgentTaskState.WAITING_AUTH || item.expiresAtMs <= now) return false
    val checkpoint = WorkflowCheckpoint.parse(workflowCheckpointJson)
    return !checkpoint.stepStarted && checkpoint.pendingApprovalId == item.approvalId
}

/** A decision may have arrived before the task's waiting state was committed. */
suspend fun reconcileTaskApproval(
    runId: String,
    approvalId: String,
    find: suspend (String) -> PendingApprovalItem?,
    deliver: suspend (PendingApprovalItem) -> Unit,
    warn: (String) -> Unit,
) {
    try {
        val item = find(approvalId) ?: return
        if (item.runId == runId) deliver(item)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        warn("Task approval reconciliation failed: " + error.safeLogType())
    }
}
