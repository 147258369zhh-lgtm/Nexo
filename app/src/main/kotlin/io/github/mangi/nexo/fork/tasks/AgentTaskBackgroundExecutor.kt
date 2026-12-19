package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.coroutineScope

/** Keeps resumed runs alive when the task-center page leaves composition. */
internal object AgentTaskBackgroundExecutor {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resumingRuns = ConcurrentHashMap.newKeySet<String>()

    suspend fun deliverDecision(context: Context, item: PendingApprovalItem, now: Long): Boolean {
        if (item.origin != PolicyOrigin.AUTOMATION_TASK || !item.approvalId.startsWith("auto-appr-")) return false
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        return when (item.status) {
            PendingApprovalStatus.REJECTED -> dao.cancelWaitingApproval(item.runId, item.approvalId, now)
            PendingApprovalStatus.APPROVED_ONCE, PendingApprovalStatus.APPROVED_RUN -> {
                val run = dao.run(item.runId) ?: return false
                if (run.state != AgentTaskState.WAITING_AUTH || item.expiresAtMs <= now) return false
                val checkpoint = WorkflowCheckpoint.parse(run.workflowCheckpointJson)
                if (checkpoint.stepStarted || checkpoint.pendingApprovalId != item.approvalId) return false
                // The Worker owns the execution and can recover after the inbox process exits.
                val operation = AgentTaskWorkScheduler.dispatchReady(context, "decision-${item.approvalId}")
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
                val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
                val coordinator = AgentTaskCoordinator(
                    dao = AgentTaskDatabase.get(appContext).agentTaskDao(),
                    runner = DefaultAgentTaskRunner(appContext),
                    runtimeCanceller = AgentTaskRuntimeCanceller { id -> runInterruptible(Dispatchers.IO) { client.cancelRun(id) } },
                    remoteCanceller = AgentTaskRemoteCanceller { agentId, remoteTaskId ->
                        cancelRemoteA2ATask(appContext, agentId, remoteTaskId)
                    },
                    resultStore = AgentTaskResultStore(appContext),
                    diagnostics = AppTaskSchedulerDiagnostics,
                    jobKernel = jobKernelForContext(appContext) { agentId, remoteTaskId ->
                        cancelRemoteA2ATask(appContext, agentId, remoteTaskId)
                    },
                )
                coroutineScope {
                    coordinator.resumeWaiting(runId, continuationInput.trim()) {
                        launch {
                            try {
                                AgentTaskWorkScheduler.refreshNextDeadline(appContext)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                AndroidAgentLogger.warn("Task resume deadline refresh failed: type=${failure.safeLogType()}")
                            }
                        }
                    }
                }
                AgentTaskWorkScheduler.refreshNextDeadline(appContext)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                RuntimeDebugTrace.taskFailure(failure.safeLogType())
                AndroidAgentLogger.warn(
                    "Scheduled task resume failed: type=${failure.safeLogType()}",
                )
            } finally {
                resumingRuns.remove(runId)
            }
        }
        return true
    }
}
