package io.github.mangi.nexo.fork.tasks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.mangi.nexo.R

/** A short, idempotent wake-up. Deadline replacement never cancels the execution worker. */
internal class AgentTaskDeadlineWorker(context: Context, parameters: WorkerParameters) : TaskDeadlineWorker(
    context, parameters, AgentTaskWorkScheduler, ::openAutomationStore,
) {
    override suspend fun getForegroundInfo(): ForegroundInfo {
        runCatching {
            applicationContext.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "定时与自动任务", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("正在唤醒定时任务")
            .setContentText("准备调度到期的自动任务")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .build()
        return ForegroundInfo(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    companion object {
        private const val CHANNEL_ID = "nexo-scheduled-tasks"
        private const val NOTIFICATION_ID = 8143
    }
}
