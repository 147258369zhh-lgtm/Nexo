package io.github.mangi.nexo.fork.tasks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.core.notification.NexoNotificationChannels

/**
 * 纯 AI 自动任务的结果通知与失败告警。
 * 与工作流 NOTIFY 步骤使用的 [AutomationNotifications] 渠道分开；通知权限关闭时返回 false，不抛异常。
 */
internal interface AutomationDeliveryNotifier {
    fun areNotificationsEnabled(): Boolean
    fun notifyResult(taskId: String, runId: String, taskTitle: String, summary: String, archiveConversationKey: String?): Boolean
    fun notifyFailure(taskId: String, taskTitle: String, body: String): Boolean
}

internal class AutomationResultNotificationManager(private val context: Context) : AutomationDeliveryNotifier {
    private val manager: NotificationManager?
        get() = context.getSystemService(NotificationManager::class.java)

    override fun areNotificationsEnabled(): Boolean =
        runCatching { manager?.areNotificationsEnabled() == true }.getOrElse {
            Log.e("AutomationDelivery", "Unable to check notification permission", it)
            false
        }

    override fun notifyResult(
        taskId: String,
        runId: String,
        taskTitle: String,
        summary: String,
        archiveConversationKey: String?,
    ): Boolean {
        if (!areNotificationsEnabled()) return false
        return runCatching {
            val nm = manager ?: return false
            NexoNotificationChannels.ensure(nm)
            val channel = NexoNotificationChannels.AUTOMATION_RESULTS
            if (nm.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            val title = taskTitle.ifBlank { "自动任务" }
            val body = summary.ifBlank { "已完成执行" }
            val intent = if (!archiveConversationKey.isNullOrBlank()) {
                NexoUiContract.launchIntent(context, NexoUiContract.ACTION_OPEN_ARCHIVED_CONVERSATION)
                    .putExtra(NexoUiContract.EXTRA_HANDOFF_SOURCE, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE)
                    .putExtra(NexoUiContract.EXTRA_CONVERSATION_KEY, archiveConversationKey)
            } else {
                taskDetailIntent(taskId)
            }
            val requestCode = ("open_run:$taskId:${archiveConversationKey.orEmpty()}").hashCode() and 0x7FFFFFFF
            val open = PendingIntent.getActivity(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.take(100))
                .setContentText(body.take(220))
                .setStyle(Notification.BigTextStyle().bigText(body.take(600)))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(resultNotificationId(taskId, runId), notification)
            true
        }.getOrElse {
            Log.e("AutomationDelivery", "Unable to post task notification", it)
            false
        }
    }

    override fun notifyFailure(taskId: String, taskTitle: String, body: String): Boolean {
        if (!areNotificationsEnabled()) return false
        return runCatching {
            val nm = manager ?: return false
            NexoNotificationChannels.ensure(nm)
            val channel = NexoNotificationChannels.AUTOMATION_ALERTS
            if (nm.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            val title = "${taskTitle.ifBlank { "自动任务" }} 执行失败"
            val text = body.ifBlank { "执行失败，请打开自动任务查看详情" }
            val open = PendingIntent.getActivity(
                context,
                ("open_task:$taskId").hashCode() and 0x7FFFFFFF,
                taskDetailIntent(taskId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.take(100))
                .setContentText(text.take(220))
                .setStyle(Notification.BigTextStyle().bigText(text.take(600)))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            // 同一任务固定通知 ID，新的失败覆盖旧的失败提醒。
            nm.notify(alertNotificationId(taskId), notification)
            true
        }.getOrElse {
            Log.e("AutomationDelivery", "Unable to post task notification", it)
            false
        }
    }

    private fun taskDetailIntent(taskId: String): Intent =
        NexoUiContract.launchIntent(context, NexoUiContract.ACTION_OPEN_SCHEDULED_TASK_DETAIL)
            .putExtra(NexoUiContract.EXTRA_SCHEDULED_TASK_ID, taskId)

    companion object {
        fun resultNotificationId(taskId: String, runId: String): Int =
            31_000 + ((taskId.hashCode() * 31 + runId.hashCode()) and 0x0FFF)

        fun alertNotificationId(taskId: String): Int =
            35_000 + (taskId.hashCode() and 0x0FFF)
    }
}
