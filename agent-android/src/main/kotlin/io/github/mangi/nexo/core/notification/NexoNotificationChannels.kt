package io.github.mangi.nexo.core.notification

import android.app.NotificationChannel
import android.app.NotificationManager

object NexoNotificationChannels {
    const val PROGRESS = "nexo_execution"
    const val ALERT = "nexo_pending_approvals"
    const val BACKGROUND = "nexo_background_commands"
    const val TRANSFER = "local-model-downloads"

    fun ensure(manager: NotificationManager) {
        val channels = listOf(
            NotificationChannel(PROGRESS, "实时任务进度", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(ALERT, "待你确认的操作", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "任务挂起等待你确认高风险或红线操作时发送提醒"
                enableVibration(true)
            },
            NotificationChannel(BACKGROUND, "后台提醒", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(TRANSFER, "传输与同步", NotificationManager.IMPORTANCE_LOW),
        )
        channels.forEach { channel ->
            if (manager.getNotificationChannel(channel.id) == null) {
                manager.createNotificationChannel(channel)
            }
        }
    }
}
