package io.github.mangi.nexo.data.repository

import android.content.Context
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import androidx.work.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOn
import androidx.core.app.NotificationCompat
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.flow

internal suspend fun NexoBackupOperations.requireIdle(context: Context) {
    requireIdle(
        context = context,
        localActiveRuns = { MemoryAutomationCapture.activeRuns.get() },
        queryActiveRunIds = {
            val active = runInterruptible(Dispatchers.IO) {
                AgentRuntimeClient(context, AndroidAgentLogger).queryActiveRuns()
            }
            (active as? AgentRuntimeClient.ActiveRunsQuery.Known)?.runIds
        },
    )
}

internal object AutoBackupScheduler {
    private const val PERIODIC = "nexo-auto-backup"
    private const val MANUAL = "nexo-auto-backup-now"
    fun observeActivity(context: Context): Flow<AutoBackupActivity> = flow {
        val manager = WorkManager.getInstance(context.applicationContext)
        emitAll(combine(manager.getWorkInfosForUniqueWorkFlow(PERIODIC), manager.getWorkInfosForUniqueWorkFlow(MANUAL)) { periodic, immediate ->
            AutoBackupActivity(
                running = (periodic + immediate).any { it.state == WorkInfo.State.RUNNING },
                immediatePending = immediate.any { !it.state.isFinished },
            )
        })
    }.flowOn(Dispatchers.IO)
    fun sync(context: Context) {
        val settings = AutoBackupStore.read(context)
        val archive = GeneratedFilesArchiveSettingsStore.read(context)
        val hasTarget = settings.tree.isNotBlank() ||
            (archive.enabled && archive.configured && archive.syncBackups && GeneratedFilesArchiveSettingsStore.hasWriteAccess(context, archive))
        val manager = WorkManager.getInstance(context)
        if (!settings.enabled || !hasTarget) { manager.cancelUniqueWork(PERIODIC); return }
        val now = ZonedDateTime.now()
        val lastSuccess = AutoBackupStore.lastSuccess(context)
        val next = AutoBackupSchedule.nextAttempt(settings, lastSuccess, now)
        // Catch up after the device was offline instead of waiting for the next calendar slot.
        val delay = if (AutoBackupSchedule.isOverdue(settings, lastSuccess, now)) 0L
        else java.time.Duration.between(now, next).toMillis()
        // Check daily so a manual backup cannot make the next due backup skip an entire interval.
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .setRequiresCharging(settings.chargingOnly)
            .apply { if (settings.unmeteredOnly) setRequiredNetworkType(NetworkType.UNMETERED) }
            .build()
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build()
        val signature = "daily-v3:${settings.days}:${settings.hour}:${settings.chargingOnly}:${settings.unmeteredOnly}"
        manager.enqueueUniquePeriodicWork(PERIODIC, if (AutoBackupStore.scheduleKey(context) == signature) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, request)
        AutoBackupStore.scheduleKey(context, signature)
    }
    fun enqueue(context: Context) {
        val request = OneTimeWorkRequestBuilder<AutoBackupWorker>().setInputData(workDataOf("manual" to true)).build()
        WorkManager.getInstance(context).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP, request)
    }
}

internal class AutoBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun getForegroundInfo(): ForegroundInfo = createForegroundInfo()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val manual = inputData.getBoolean("manual", false)
        val previousSuccess = AutoBackupStore.lastSuccess(context)
        try {
            val (settings, password) = AutoBackupSettingsRepository.snapshotForBackup(context, manual)
                ?: return@withContext Result.success()
            // Full archives can take longer than the ordinary background worker window.
            try {
                setForeground(createForegroundInfo())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Automatic backup foreground promotion failed: ${failure.javaClass.simpleName}")
            }
            NexoBackupOperations.exclusive(backup = true) {
                NexoBackupOperations.requireIdle(context)
                AutoBackupDocuments.save(context, settings, password)
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            if (AutoBackupStore.lastSuccess(context) == previousSuccess) AutoBackupStore.status(context, "备份已中断，等待下次执行")
            throw cancelled
        } catch (failure: Exception) {
            val retry = runAttemptCount < 3
            val detail = failure.message ?: "请检查目录权限"
            AutoBackupStore.status(context, "自动备份未完成 · $detail" + if (retry) "（系统稍后重试）" else "（请处理后重新备份）")
            if (retry) Result.retry() else Result.failure()
        }
    }

    private fun createForegroundInfo(): ForegroundInfo {
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "自动备份", NotificationManager.IMPORTANCE_LOW),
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
            .setContentTitle("自动备份")
            .setContentText("正在整理应用数据")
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

    private companion object {
        const val CHANNEL_ID = "nexo-auto-backup"
        const val NOTIFICATION_ID = 8141
    }

}

internal data class AutoBackupActivity(val running: Boolean = false, val immediatePending: Boolean = false)
