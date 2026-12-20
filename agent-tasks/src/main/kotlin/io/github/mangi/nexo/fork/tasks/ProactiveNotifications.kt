package io.github.mangi.nexo.fork.tasks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

class ProactiveNotifications(
    private val icon: Int,
    private val launchIntent: (Context, String?) -> Intent,
) {
    private companion object {
        const val HEADS_UP_CHANNEL_ID = "nexo-proactive-heads-up"
        const val DIGEST_NOTIFICATION_CHANNEL_ID = "nexo-proactive-digest"
    }

    fun postHeadsUp(
        context: Context,
        id: String,
        title: String,
        text: String,
    ): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(
                HEADS_UP_CHANNEL_ID,
                "主动助手重要提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        if (manager.getNotificationChannel(HEADS_UP_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val open = PendingIntent.getActivity(
            context,
            id.hashCode(),
            launchIntent(context, null),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, HEADS_UP_CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title.take(100))
            .setContentText(text.take(300))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(2_000)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        manager.notify(id.hashCode(), notification)
        return true
    }

    internal fun postDigest(
        appContext: Context,
        period: ProactiveDigestPeriod,
        title: String,
        summary: String,
        fullBody: String,
        openDigestChat: Boolean,
    ): Boolean = tryProactiveSource {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(
                DIGEST_NOTIFICATION_CHANNEL_ID,
                DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_TITLE,
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        if (manager.getNotificationChannel(DIGEST_NOTIFICATION_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val target = launchIntent(appContext, DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID.takeIf { openDigestChat })
        val requestCode = ("digest-notif:${period.name}").hashCode()
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            requestCode,
            target,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, DIGEST_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title.take(100))
            .setContentText(summary.ifBlank { title }.take(200))
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullBody.take(3_500)))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(requestCode, notification)
        true
    }.getOrDefault(false)
}
