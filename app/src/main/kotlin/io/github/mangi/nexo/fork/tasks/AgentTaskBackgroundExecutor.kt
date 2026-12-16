package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace
import io.github.mangi.nexo.fork.jobs.NexoJobKernel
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

    fun resumeWaiting(context: Context, runId: String, continuationInput: String): Boolean {
        if (continuationInput.isBlank() || !resumingRuns.add(runId)) return false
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
                    jobKernel = NexoJobKernel.forContext(appContext) { agentId, remoteTaskId ->
                        cancelRemoteA2ATask(appContext, agentId, remoteTaskId)
                    },
                    delivery = AutomationDelivery(
                        AgentTaskDatabase.get(appContext).agentTaskDao(),
                        AutomationResultNotificationManager(appContext),
                    ),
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
