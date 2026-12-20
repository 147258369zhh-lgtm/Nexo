package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.tasks.TaskWorkScheduler.Companion.READY_DISPATCH
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
    protected abstract fun createTaskRunner(): AgentTaskRunner
    protected abstract fun createCanceller(): AgentTaskRuntimeCanceller
    protected abstract fun createCoordinator(
        dao: AgentTaskDao,
        foregroundRunner: AgentTaskRunner,
        runtimeCanceller: AgentTaskRuntimeCanceller,
        maxConcurrentRuns: Int,
    ): AgentTaskCoordinator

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
            // Promote within WorkManager's background/expedited grace window when work is ready
            // so non-root scheduled tasks have a valid foreground host while executing.
            if (readyDispatch) promoteForegroundSafely()
            // Explicit manual/calendar dispatch must not wait on state probes (e.g. location).
            if (!readyDispatch) triggers.poll(applicationContext, eventType, inputData.getString("eventKey").orEmpty(), eventPayload, inputData.getLong("eventAt", 0).takeIf { it > 0 })
            val dao = triggers.storage(applicationContext).tasks
            val now = System.currentTimeMillis()
            val hasPendingWork = readyDispatch ||
                dao.nextClaimableRunId(now) != null ||
                (dao.earliestNextRunAt()?.let { it <= now } == true)
            if (hasPendingWork) promoteForegroundSafely()
            val runtimeCanceller = createCanceller()
            val maxConcurrentRuns = AgentTaskSchedulerSettings.maxConcurrentRuns(applicationContext)
            val baseRunner = createTaskRunner()
            val foregroundRunner = object : AgentTaskRunner by baseRunner {
                override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                    promoteForegroundSafely()
                    return baseRunner.execute(request)
                }
            }
            val coordinator = createCoordinator(dao, foregroundRunner, runtimeCanceller, maxConcurrentRuns)
            val summary = coroutineScope {
                coordinator.tick(maxRuns = maxConcurrentRuns) {
                    // Leases are durable now. Rearm concurrently, before waiting for execution.
                    launch {
                        try {
                            scheduler.refreshNextDeadline(applicationContext)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            AndroidAgentLogger.warn("Task deadline pre-dispatch refresh failed: type=${failure.safeLogType()}")
                        }
                    }
                }
            }
            // Keep queue draining independent of completion-event probes, too.
            if (summary.executedRuns > 0 && dao.executingCount() < maxConcurrentRuns &&
                (dao.nextClaimableRunId(System.currentTimeMillis()) != null || dao.waitingStepIds().isNotEmpty())) {
                scheduler.dispatchReady(applicationContext, "drain-$id")
            }
            triggers.poll(applicationContext)
            scheduler.refreshNextDeadline(applicationContext)
            if (summary.executedRuns > 0 || summary.materialization.queuedRuns > 0) {
                AndroidAgentLogger.info("Scheduled task dispatch: claimed=${summary.executedRuns} queued=${summary.materialization.queuedRuns}")
            }
            Result.success()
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
