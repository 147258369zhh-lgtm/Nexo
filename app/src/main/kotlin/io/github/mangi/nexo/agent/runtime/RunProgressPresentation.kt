package io.github.mangi.nexo.agent.runtime

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.notification.NexoNotificationChannels
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType

/** Presentation only. A request or a granted permission does not prove promotion. */
internal object RunProgressPresentation {
    data class GuiAction(val runId: String, val resume: Boolean)
    data class NotificationKey(
        val text: String, val shortText: String, val promoted: Boolean, val guiAction: GuiAction?,
        val modelName: String = "",
    )

    data class Health(val permitted: Boolean, val eligible: Boolean, val promoted: Boolean)

    fun request(builder: Notification.Builder) {
        if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            builder.setRequestPromotedOngoing(true)
        } else if (Build.VERSION.SDK_INT >= 36) {
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
        }
    }

    fun health(context: Context): Health? {
        if (Build.VERSION.SDK_INT < 36) return null
        return try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = NexoNotificationChannels.PROGRESS
            val allowed = manager.areNotificationsEnabled() && manager.canPostPromotedNotifications() &&
                manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
            val active = manager.activeNotifications.firstOrNull {
                it.id == AgentExecutionService.NOTIFICATION_ID && it.notification.channelId == channel &&
                    it.notification.extras.getBoolean("android.requestPromotedOngoing")
            }?.notification
            // Never post a notification for a health check.
            val candidate = active ?: Notification.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_notification).setContentTitle(context.getString(R.string.execution_title))
                .setOngoing(true).setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
                .also(::request).build()
            val eligible = candidate.hasPromotableCharacteristics()
            Health(allowed, eligible, allowed && eligible && active != null &&
                active.flags and Notification.FLAG_PROMOTED_ONGOING != 0)
        } catch (failure: RuntimeException) {
            AndroidAgentLogger.warn("Progress notification check failed: type=${failure.safeLogType()}")
            Health(false, false, false)
        }
    }
}
