package io.github.mangi.nexo.core.notification

import android.app.NotificationChannel
import android.app.NotificationManager

object NexoNotificationChannels {
    const val PROGRESS = "nexo_execution"
    const val ALERT = "nexo_pending_approvals"
    const val BACKGROUND = "nexo_background_commands"
    const val TRANSFER = "local-model-downloads"
    const val AUTOMATION_RESULTS = "automation-result-delivery"
    const val AUTOMATION_ALERTS = "automation-failure-alerts"

    fun ensure(manager: NotificationManager) {
        val channels = listOf(
            NotificationChannel(PROGRESS, "实时任务进度", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ALERT, "待你确认的操作", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "任务挂起等待你确认高风险或红线操作时发送提醒"
                enableVibration(true)
            },
            NotificationChannel(BACKGROUND, "后台提醒", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(TRANSFER, "传输与同步", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(AUTOMATION_RESULTS, "自动任务结果", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(AUTOMATION_ALERTS, "自动任务失败提醒", NotificationManager.IMPORTANCE_HIGH),
        )
        channels.forEach { channel ->
            if (manager.getNotificationChannel(channel.id) == null) {
                manager.createNotificationChannel(channel)
            }
        }
    }
}
