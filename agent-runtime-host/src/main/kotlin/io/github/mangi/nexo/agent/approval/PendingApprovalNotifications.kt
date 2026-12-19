package io.github.mangi.nexo.agent.approval

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import java.util.concurrent.ConcurrentHashMap

/**
 * Posts and cancels high-priority Android notifications for suspended `WAITING_FOR_APPROVAL` items
 * on channel `"nexo_pending_approvals"` ("待你确认的操作") with a deep link to the Pending Approval Inbox.
 */
class PendingApprovalNotifications(
    private val smallIcon: Int,
    private val largeBadge: (Context, Boolean) -> Bitmap?,
) {
    val CHANNEL_ID: String = "nexo_pending_approvals"
    private val CHANNEL_NAME: String = "待你确认的操作"
    private val CHANNEL_DESCRIPTION: String = "任务挂起等待你确认高风险或红线操作时发送提醒"
    private val ACTION_OPEN_PENDING_APPROVAL_INBOX: String = "io.github.mangi.nexo.action.OPEN_PENDING_APPROVAL_INBOX"
    private val EXTRA_OPEN_PENDING_APPROVALS: String = "nexo.extra.open_pending_approvals"
    private val EXTRA_APPROVAL_ID: String = "nexo.extra.pending_approval_id"
    private val EXTRA_RUN_ID: String = "nexo.extra.pending_approval_run_id"

    private val activePostedIds = ConcurrentHashMap<String, Int>()

    private fun ensureChannel(context: Context): NotificationManager? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = CHANNEL_DESCRIPTION
                enableVibration(true)
            }
            manager.createNotificationChannel(channel)
        }
        return manager
    }

    fun notifyPending(context: Context, item: PendingApprovalItem): Boolean {
        val appContext = context.applicationContext ?: context
        val manager = ensureChannel(appContext) ?: return false
        val notificationId = notificationIdFor(item.approvalId)
        val launchIntent = buildDeepLinkIntent(appContext, item)
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = item.redLine?.let { "安全红线待确认：${it.displayLabel}" }
            ?: item.title.ifBlank { "待你确认的操作" }
        val body = "${item.who} · ${item.what} → ${item.target}".take(240)
        val isRedLine = item.redLine != null
        val accentColor = if (isRedLine) RED_LINE_ACCENT_COLOR else BRAND_ACCENT_COLOR
        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setColor(accentColor)
            .setSubText(if (isRedLine) "安全红线" else "等待审批")
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$body\n${item.reason.take(240)}"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(
                0,
                if (isRedLine) "查看并确认" else "去审核",
                pendingIntent,
            )
        largeBadge(appContext, isRedLine)?.let { builder.setLargeIcon(it) }
        val notification = builder.build()
        return try {
            manager.notify(notificationId, notification)
            activePostedIds[item.approvalId] = notificationId
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun cancel(context: Context, approvalId: String) {
        val appContext = context.applicationContext ?: context
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        val id = activePostedIds.remove(approvalId) ?: notificationIdFor(approvalId)
        runCatching { manager.cancel(id) }
    }

    private fun buildDeepLinkIntent(context: Context, item: PendingApprovalItem): Intent {
        val base = context.packageManager?.getLaunchIntentForPackage(context.packageName)
            ?: Intent(ACTION_OPEN_PENDING_APPROVAL_INBOX).setPackage(context.packageName)
        return base.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_OPEN_PENDING_APPROVALS, true)
            putExtra(EXTRA_APPROVAL_ID, item.approvalId)
            putExtra(EXTRA_RUN_ID, item.runId)
        }
    }

    private val BRAND_ACCENT_COLOR = 0xFF3482FF.toInt()
    private val RED_LINE_ACCENT_COLOR = 0xFFE53935.toInt()

    private fun notificationIdFor(approvalId: String): Int =
        0x4E58_0000 or (approvalId.hashCode() and 0xFFFF)

    @VisibleForTesting
    fun isTrackedPosted(approvalId: String): Boolean = activePostedIds.containsKey(approvalId)

    @VisibleForTesting
    fun clearTrackedForTests() {
        activePostedIds.clear()
    }
}
