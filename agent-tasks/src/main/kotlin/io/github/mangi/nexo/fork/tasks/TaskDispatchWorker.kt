package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.tasks.TaskWorkScheduler.Companion.READY_DISPATCH
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

abstract class TaskDispatchWorker(
    appContext: Context,
    workerParams: WorkerParameters,
    private val scheduler: TaskWorkScheduler,
    private val triggers: AutomationTriggerEngine,
    private val diagnostics: TaskSchedulerDiagnostics,
) : CoroutineWorker(appContext, workerParams) {
    protected abstract val executionScope: CoroutineScope
    protected abstract fun createTaskRunner(): AgentTaskRunner
    protected abstract fun createCanceller(): AgentTaskRuntimeCanceller
    protected abstract suspend fun acquireExecution(id: String, onStop: () -> Unit): Boolean
    protected abstract fun releaseExecution(id: String)
    protected abstract fun createCoordinator(
        dao: AgentTaskDao,
        foregroundRunner: AgentTaskRunner,
        runtimeCanceller: AgentTaskRuntimeCanceller,
        maxConcurrentRuns: Int,
    ): AgentTaskCoordinator

    protected open suspend fun notifyOpenAttention(dao: AgentTaskDao) = Unit

    private val foregroundMutex = Mutex()
    @Volatile private var foregroundPromoted = false

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val eventType = inputData.getString("eventType")
            val eventPayload = if (eventType == null) JSONObject() else {
                val payload = AutomationEventRouter.decodePayload(eventType, inputData.getString("eventPayload"))
                if (payload == null) {
                    AndroidAgentLogger.warn("Rejected malformed automation event")
                    return@withContext Result.failure()
                }
                payload
            }
            val readyDispatch = inputData.getBoolean(READY_DISPATCH, false)
            // Explicit manual/calendar dispatch must not wait on state probes (e.g. location).
            if (!readyDispatch) triggers.poll(applicationContext, eventType, inputData.getString("eventKey").orEmpty(), eventPayload, inputData.getLong("eventAt", 0).takeIf { it > 0 })
            val dao = triggers.storage(applicationContext).tasks
            val runtimeCanceller = createCanceller()
            val maxConcurrentRuns = AgentTaskSchedulerSettings.maxConcurrentRuns(applicationContext)
            val coordinator = createCoordinator(dao, createTaskRunner(), runtimeCanceller, maxConcurrentRuns)
            val prepared = CompletableDeferred<Boolean>()
            val proceed = CompletableDeferred<Unit>()
            val leaseId = "scheduled-task-$id-${java.util.UUID.randomUUID()}"
            val stopped = AtomicBoolean()
            // Owned by the host application after the service acknowledges the lease.
            val job = executionScope.launch(Dispatchers.IO) {
                val dispatchJob = coroutineContext.job
                try {
                    val summary = coordinator.tick(maxRuns = maxConcurrentRuns) { claimed ->
                        notifyOpenAttention(dao)
                        if (claimed.isEmpty()) return@tick
                        scheduler.refreshNextDeadline(applicationContext)
                        // Hold the WorkManager notification only during the short transfer.
                        promoteForegroundSafely()
                        val acquired = acquireExecution(leaseId) {
                            // ExecutionStopQueue runs this callback off Main, independent of the worker.
                            stopped.set(true)
                            try {
                                runBlocking { cancelClaims(coordinator, claimed) }
                            } finally {
                                dispatchJob.cancel()
                            }
                        }
                        check(acquired) { "Execution service handoff failed" }
                        prepared.complete(true)
                        proceed.await()
                    }
                    if (summary.executedRuns > 0 && dao.executingCount() < maxConcurrentRuns &&
                        (dao.nextClaimableRunId(System.currentTimeMillis()) != null || dao.waitingStepIds().isNotEmpty())) {
                        scheduler.dispatchReady(applicationContext, "drain-$id").result.get(5, TimeUnit.SECONDS)
                    }
                    notifyOpenAttention(dao)
                    triggers.poll(applicationContext)
                    scheduler.refreshNextDeadline(applicationContext)
                    prepared.complete(true) // No claims: finish polling before returning.
                } catch (cancelled: CancellationException) {
                    prepared.complete(false)
                    throw cancelled
                } catch (failure: Throwable) {
                    AndroidAgentLogger.warn("Scheduled task dispatch failed: type=${failure.safeLogType()}")
                    diagnostics.taskFailure(failure.safeLogType())
                    prepared.complete(false)
                } finally {
                    releaseExecution(leaseId)
                }
            }
            job.invokeOnCompletion { prepared.complete(false) }
            var handedOff = false
            try {
                if (withTimeoutOrNull(45_000L) { prepared.await() } != true) {
                    return@withContext if (stopped.get()) Result.success() else Result.retry()
                }
                proceed.complete(Unit)
                handedOff = true
                Result.success()
            } finally {
                if (!handedOff) job.cancel()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            AndroidAgentLogger.warn(
                "Scheduled task worker failed: type=${failure.safeLogType()}",
            )
            diagnostics.taskFailure(failure.safeLogType())
            Result.retry()
        }
    }

    // Each run commits its own durable cancellation before touching the runtime.
    // A failed or cancelled runtime callback must not strand another claim.
    private suspend fun cancelClaims(coordinator: AgentTaskCoordinator, claimed: List<String>) = supervisorScope {
        claimed.forEach { runId ->
            launch {
                try {
                    coordinator.cancelRun(runId)
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    AndroidAgentLogger.warn("Scheduled task cancellation failed: type=${failure.safeLogType()}")
                }
            }
        }
    }

    /**
     * Promotes WorkManager's `SystemForegroundService` (type `dataSync`) cleanly when tasks are due.
     * Denials (e.g., Android background FGS restrictions) degrade gracefully without failing the
     * worker, while coroutine cancellation is always rethrown.
     */
    suspend fun promoteForegroundSafely(): Boolean {
        if (foregroundPromoted) return true
        return foregroundMutex.withLock {
            if (foregroundPromoted) return@withLock true
            try {
                setForeground(getForegroundInfo())
                foregroundPromoted = true
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn(
                    "Scheduled task worker foreground promotion unavailable: type=${failure.safeLogType()}",
                )
                false
            }
        }
    }

}
