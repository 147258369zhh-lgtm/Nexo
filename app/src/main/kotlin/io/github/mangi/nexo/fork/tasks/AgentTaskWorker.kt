package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.core.notification.NexoNotificationChannels
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AgentExecutionService
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** WorkManager entry point for schedule materialization and one serialized task dispatch. */
internal open class AgentTaskWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : TaskDispatchWorker(appContext, workerParams, AgentTaskWorkScheduler, AutomationTriggers, AppTaskSchedulerDiagnostics) {
    companion object {
        private const val CHANNEL_ID = NexoNotificationChannels.PROGRESS
        private const val NOTIFICATION_ID = 8142
    }

    override val executionScope get() = io.github.mangi.nexo.NexoApp.scopeFor(applicationContext)

    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo()

    override suspend fun notifyOpenAttention(dao: AgentTaskDao) {
        TaskAttentionNotifications.showOpen(applicationContext, dao)
    }

    override fun createTaskRunner(): AgentTaskRunner = DefaultAgentTaskRunner(applicationContext)

    override suspend fun acquireExecution(id: String, onStop: () -> Unit): Boolean =
        AgentExecutionService.acquireForHandoff(applicationContext, id, onStop)

    override fun releaseExecution(id: String) = AgentExecutionService.release(id)

    override fun createCanceller(): AgentTaskRuntimeCanceller {
        val runtimeClient = AgentRuntimeClient(applicationContext, AndroidAgentLogger)
        return AgentTaskRuntimeCanceller { runId -> runInterruptible(Dispatchers.IO) { runtimeClient.cancelRun(runId) } }
    }

    override fun createCoordinator(
        dao: AgentTaskDao,
        foregroundRunner: AgentTaskRunner,
        runtimeCanceller: AgentTaskRuntimeCanceller,
        maxConcurrentRuns: Int,
    ) = AgentTaskCoordinator(
        dao = dao,
        delivery = AutomationDelivery(dao, AutomationResultNotificationManager(applicationContext)),
        runner = foregroundRunner,
        runtimeCanceller = runtimeCanceller,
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

    private fun createForegroundInfo(): ForegroundInfo {
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java)?.let(NexoNotificationChannels::ensure)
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
