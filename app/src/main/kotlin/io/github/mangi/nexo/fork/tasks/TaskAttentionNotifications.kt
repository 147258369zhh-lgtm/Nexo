package io.github.mangi.nexo.fork.tasks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import io.github.mangi.nexo.R
import io.github.mangi.nexo.application.tasks.AutomationTaskActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object TaskAttentionNotifications {
    private const val CHANNEL = "nexo_task_attention"
    private const val ACTION_RUN = "io.github.mangi.nexo.action.RUN_MISSED_TASK"
    private const val EXTRA_RUN_ID = "run_id"
    private const val EXTRA_ATTENTION_ID = "attention_id"

    private val notificationLock = Mutex()

    suspend fun showOpen(context: Context, dao: AgentTaskDao) = notificationLock.withLock {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return@withLock
        val prefs = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        val previous = prefs.getStringSet("posted", emptySet()).orEmpty()
        val pending = dao.openAttention().filter {
            it.kind == AgentTaskAttentionKind.MISSED_RUN_DECISION ||
                it.kind == AgentTaskAttentionKind.INPUT_REQUIRED || it.kind == AgentTaskAttentionKind.AUTH_REQUIRED
        }
        val posted = previous.intersect(pending.map { it.id }.toSet()).toMutableSet()
        (previous - posted).forEach { manager.cancel(it, 0) }
        if (manager.areNotificationsEnabled() && pending.isNotEmpty()) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "任务等待处理", NotificationManager.IMPORTANCE_HIGH))
            if (manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE) {
                for (attention in pending) {
                    if (attention.id in posted) continue
                    try {
                        post(context, manager, attention)
                        posted += attention.id
                    } catch (failure: SecurityException) {
                        Log.w("TaskAttention", "Notification permission unavailable", failure)
                    }
                }
            }
        }
        if (posted != previous) prefs.edit().putStringSet("posted", posted).apply()
    }

    private fun post(context: Context, manager: NotificationManager, attention: AgentTaskAttentionEntity) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
        val open = launch?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(attention.title)
            .setContentText(attention.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(attention.body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(open)
        if (attention.kind == AgentTaskAttentionKind.MISSED_RUN_DECISION) {
            val action = Intent(context, TaskAttentionActionReceiver::class.java)
                .setAction(ACTION_RUN)
                .setData(android.net.Uri.parse("nexo-task://missed/${android.net.Uri.encode(attention.runId)}"))
                .putExtra(EXTRA_RUN_ID, attention.runId)
                .putExtra(EXTRA_ATTENTION_ID, attention.id)
            val pending = PendingIntent.getBroadcast(context, 0, action, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, "立即运行", pending)
        }
        manager.notify(attention.id, 0, builder.build())
    }

    fun attentionId(intent: Intent): String? = intent.getStringExtra(EXTRA_ATTENTION_ID)

    fun runId(intent: Intent): String? =
        intent.takeIf { it.action == ACTION_RUN }?.getStringExtra(EXTRA_RUN_ID)?.takeIf { it.isNotBlank() }
}

internal class TaskAttentionActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val runId = TaskAttentionNotifications.runId(intent) ?: return
        val pending = goAsync()
        io.github.mangi.nexo.NexoApp.scopeFor(context).launch(Dispatchers.IO) {
            try {
                if (AutomationTaskActions.queueMissedRun(context.applicationContext, runId)) {
                    TaskAttentionNotifications.attentionId(intent)?.let { attentionId ->
                        context.getSystemService(NotificationManager::class.java)?.cancel(attentionId, 0)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w("TaskAttention", "Missed task dispatch failed", failure)
            } finally {
                pending.finish()
            }
        }
    }
}
