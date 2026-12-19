package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** WorkManager entry point for schedule materialization and one serialized task dispatch. */
internal open class AgentTaskWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    private val foregroundMutex = Mutex()
    @Volatile private var foregroundPromoted = false

    companion object {
        const val READY_DISPATCH = "ready_dispatch"
        private const val CHANNEL_ID = "nexo-scheduled-tasks"
        private const val NOTIFICATION_ID = 8142
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val eventType = inputData.getString("eventType")
            val eventPayload = if (eventType == null) org.json.JSONObject() else {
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
            if (!readyDispatch) AutomationTriggers.poll(applicationContext, eventType, inputData.getString("eventKey").orEmpty(), eventPayload, inputData.getLong("eventAt", 0).takeIf { it > 0 })
            val dao = AgentTaskDatabase.get(applicationContext).agentTaskDao()
            val now = System.currentTimeMillis()
            val hasPendingWork = readyDispatch ||
                dao.nextClaimableRunId(now) != null ||
                (dao.earliestNextRunAt()?.let { it <= now } == true)
            if (hasPendingWork) promoteForegroundSafely()
            val runtimeClient = AgentRuntimeClient(applicationContext, AndroidAgentLogger)
            val maxConcurrentRuns = AgentTaskSchedulerSettings.maxConcurrentRuns(applicationContext)
            val baseRunner = createTaskRunner()
            val foregroundRunner = object : AgentTaskRunner by baseRunner {
                override suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
                    promoteForegroundSafely()
                    return baseRunner.execute(request)
                }
            }
            val coordinator = AgentTaskCoordinator(
                dao = dao,
                runner = foregroundRunner,
                runtimeCanceller = AgentTaskRuntimeCanceller { runId -> runInterruptible(Dispatchers.IO) { runtimeClient.cancelRun(runId) } },
                remoteCanceller = AgentTaskRemoteCanceller { agentId, remoteTaskId ->
                    cancelRemoteA2ATask(applicationContext, agentId, remoteTaskId)
                },
                maxConcurrentRuns = maxConcurrentRuns,
                resultStore = AgentTaskResultStore(applicationContext),
                diagnostics = AppTaskSchedulerDiagnostics,
                jobKernel = jobKernelForContext(applicationContext) { agentId, remoteTaskId ->
                    cancelRemoteA2ATask(applicationContext, agentId, remoteTaskId)
                },
            )
            val summary = coroutineScope {
                coordinator.tick(maxRuns = maxConcurrentRuns) {
                    // Leases are durable now. Rearm concurrently, before waiting for execution.
                    launch {
                        try {
                            AgentTaskWorkScheduler.refreshNextDeadline(applicationContext)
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
                AgentTaskWorkScheduler.dispatchReady(applicationContext, "drain-$id")
            }
            AutomationTriggers.poll(applicationContext)
            AgentTaskWorkScheduler.refreshNextDeadline(applicationContext)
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
            RuntimeDebugTrace.taskFailure(failure.safeLogType())
            Result.retry()
        }
    }

    internal open fun createTaskRunner(): AgentTaskRunner = DefaultAgentTaskRunner(applicationContext)

    /**
     * Promotes WorkManager's `SystemForegroundService` (type `dataSync`) cleanly when tasks are due.
     * Denials (e.g., Android background FGS restrictions) degrade gracefully without failing the
     * worker, while coroutine cancellation is always rethrown.
     */
    internal suspend fun promoteForegroundSafely(): Boolean {
        if (foregroundPromoted) return true
        return foregroundMutex.withLock {
            if (foregroundPromoted) return@withLock true
            try {
                setForeground(createForegroundInfo())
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

    private fun createForegroundInfo(): ForegroundInfo {
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "定时与自动任务", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val launch = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                applicationContext,
                0,
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("定时任务运行中")
            .setContentText("正在执行后台自动任务")
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(pending)
            .build()
        return ForegroundInfo(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }
}
