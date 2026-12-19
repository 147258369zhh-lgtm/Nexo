package io.github.mangi.nexo.agent.capability

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.core.NexoUiContract
import java.util.concurrent.TimeUnit

internal fun SkillUpdateService(context: Context): SkillUpdateService {
    val app = context.applicationContext
    return SkillUpdateService(
        store = SkillUpdateStore(app),
        loadInstalled = { SkillRuntime.createIndexService(app).listSkillsForManagement(forceRefresh = true) },
        search = { SkillMarketService(app).use { it.search() } },
        onUpdates = { updates -> SkillUpdateNotifications.show(app, updates) },
    )
}

internal object SkillUpdateSettingsStore {
    private const val FILE = "capability_skill_updates"
    private const val KEY_ENABLED = "automatic"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        SkillUpdateScheduler.sync(context)
    }
}

internal object SkillUpdateScheduler {
    private const val PERIODIC = "nexo-skill-update-check"
    private const val MANUAL = "nexo-skill-update-check-now"
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun sync(context: Context) {
        val manager = WorkManager.getInstance(context.applicationContext)
        if (!SkillUpdateSettingsStore.enabled(context)) {
            manager.cancelUniqueWork(PERIODIC)
            return
        }
        val request = PeriodicWorkRequestBuilder<SkillUpdateWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(6, TimeUnit.HOURS)
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun checkNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<SkillUpdateWorker>()
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            MANUAL,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}

internal class SkillUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        return try {
            SkillUpdateService(applicationContext).check(notify = true)
            Result.success()
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}

private object SkillUpdateNotifications {
    private const val CHANNEL = "skill-updates"
    private const val NOTIFICATION_ID = 0x45544101

    fun show(context: Context, updates: List<SkillMarketItem>) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Skill 更新", NotificationManager.IMPORTANCE_DEFAULT),
            )
            val intent = PendingIntent.getActivity(
                context,
                0,
                NexoUiContract.launchIntent(context).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val names = updates.take(2).joinToString(" · ") { it.displayName }
            val suffix = if (updates.size > 2) " 等 ${updates.size} 个" else ""
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("发现 ${updates.size} 个 Skill 更新")
                .setContentText(names + suffix)
                .setContentIntent(intent)
                .setAutoCancel(true)
                .build()
            if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION_ID, notification)
        }
    }
}
