package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.core.notification.NexoNotificationChannels
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.NexoUiContract

internal object BackgroundCommandNotification {
    // Android persists notification preferences by channel ID across app upgrades.
    private const val CHANNEL = NexoNotificationChannels.BACKGROUND
    private const val NOTIFICATION_ID = 1124

    fun show(context: Context, task: DetachedTask) {
        val manager = context.getSystemService(NotificationManager::class.java)
        NexoNotificationChannels.ensure(manager)
        val open = PendingIntent.getActivity(context, 0,
            NexoUiContract.launchIntent(context, NexoUiContract.ACTION_OPEN_TERMINAL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = when (task.commandStatus) {
            "completed" -> "后台命令已完成"
            "timed_out" -> "后台命令已超时"
            "stopped" -> "后台命令已停止"
            "interrupted" -> "后台命令已中断"
            else -> "后台命令执行失败"
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(task.description.ifBlank { "在终端的后台任务中查看状态和日志" })
            .setSubText(task.exitCode?.let { "退出码 $it" })
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        if (manager.areNotificationsEnabled()) manager.notify(task.id, NOTIFICATION_ID, notification)
    }
}
