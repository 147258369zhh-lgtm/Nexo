package io.github.mangi.nexo.fork.tasks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.NexoUiContract

internal open class AutomationMonitorService : AutomationEventMonitor(
    commands = Companion,
    triggers = AutomationTriggers,
    scheduler = AgentTaskWorkScheduler,
    geofences = ProactiveGeofenceHelper,
    maxConcurrentRuns = AgentTaskSchedulerSettings::maxConcurrentRuns,
    warnPoll = { message -> AndroidAgentLogger.warnThrottled("automation_monitor_poll_failed", message = message) },
) {
    override fun monitorNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("automation-monitor", "自动任务监听", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 1762, NexoUiContract.launchIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1763, Intent(this, io.github.mangi.nexo.fork.tasks.AutomationMonitorService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, "automation-monitor").setSmallIcon(R.drawable.ic_notification).setContentTitle("自动任务监听中")
            .setContentText("设备事件与已授权目录").setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止监听", stop).build()).build()
    }

    companion object : AutomationMonitorCommands(
        service = AutomationMonitorService::class.java,
        logger = AndroidAgentLogger,
        fallback = { context, key -> AgentTaskWorkScheduler.dispatchReady(context, key) },
    )
}
