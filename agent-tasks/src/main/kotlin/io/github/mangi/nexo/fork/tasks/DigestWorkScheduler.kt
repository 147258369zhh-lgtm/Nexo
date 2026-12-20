package io.github.mangi.nexo.fork.tasks

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.concurrent.TimeUnit

class DigestWorkScheduler(
    private val worker: Class<out ProactiveDigestWork>,
    private val receiver: Class<out BroadcastReceiver>,
    private val logger: AgentLogger,
) {
    companion object {
        const val ACTION_DIGEST_ALARM = "io.github.zhh_lgtm.nexo.action.PROACTIVE_DIGEST_ALARM"
        private const val DIGEST_ALARM_REQUEST_CODE = 49_211
        private const val PERIODIC_WORK_NAME = "nexo_proactive_digest_watch"
        private const val IMMEDIATE_WORK_NAME = "nexo_proactive_digest_immediate"
        private const val PERIODIC_INTERVAL_MINUTES = 30L
    }

    fun sync(context: Context) {
        val appContext = context.applicationContext ?: context
        // Always keep the periodic worker scheduled so Plugin 2.0 Live Space watchers continue
        // ticking independently even when Proactive Assistant (Muse) is toggled off.
        runCatching {
            val wm = WorkManager.getInstance(appContext)
            val request = PeriodicWorkRequest.Builder(
                worker,
                PERIODIC_INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .build()
            wm.enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }.onFailure { err ->
            logger.warn("Proactive digest schedule sync failed: type=${err.safeLogType()}")
        }
        syncNextDigestAlarm(appContext)
    }

    private fun syncNextDigestAlarm(appContext: Context) {
        runCatching {
            val alarm = appContext.getSystemService(AlarmManager::class.java) ?: return
            val intent = Intent(appContext, receiver).setAction(ACTION_DIGEST_ALARM)
            val settings = AttentionGovernancePrefs(appContext).readSettings()
            val nextAt = ProactiveDigestScan.nextDigestTriggerEpochMs(settings)
            if (nextAt == null) {
                PendingIntent.getBroadcast(
                    appContext,
                    DIGEST_ALARM_REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
                )?.let { existing ->
                    alarm.cancel(existing)
                    existing.cancel()
                }
                return
            }
            val pending = PendingIntent.getBroadcast(
                appContext,
                DIGEST_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            if (alarm.canScheduleExactAlarms()) {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pending)
            } else {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt, pending)
            }
        }.onFailure { err ->
            logger.warn("Proactive digest alarm sync skipped: type=${err.safeLogType()}")
        }
    }

    fun triggerImmediateScan(context: Context, manual: Boolean = true) {
        val appContext = context.applicationContext ?: context
        runCatching {
            val data = androidx.work.workDataOf(ProactiveDigestWork.KEY_MANUAL to manual)
            val request = OneTimeWorkRequest.Builder(worker)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(appContext)
                .enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
