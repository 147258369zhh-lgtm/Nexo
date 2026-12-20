package io.github.mangi.nexo.fork.tasks

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType

class TaskDeadlineAlarm(private val receiver: Class<out BroadcastReceiver>) {
    private val ACTION = "io.github.zhh_lgtm.nexo.AUTOMATION_DEADLINE"
    private val REQUEST_CODE = 34641
    private var armedAt: Long? = null

    @Synchronized fun sync(context: Context, epochMillis: Long?) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, receiver).setAction(ACTION)
        val allowed = epochMillis != null && alarm.canScheduleExactAlarms()
        if (!allowed) {
            PendingIntent.getBroadcast(context, REQUEST_CODE, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)?.let {
                alarm.cancel(it)
                it.cancel()
            }
            armedAt = null
            return
        }
        if (armedAt == epochMillis) return
        val pending = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, PendingIntent.FLAG_IMMUTABLE)
        try {
            alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, checkNotNull(epochMillis), pending)
            armedAt = epochMillis
        } catch (denied: SecurityException) {
            armedAt = null
            AndroidAgentLogger.warnThrottled("task_alarm_permission") { "Task exact alarm unavailable; WorkManager retained" }
        }
    }

    @Synchronized private fun accept(action: String?): Boolean {
        if (action != ACTION) return false
        armedAt = null
        return true
    }

    fun deliver(context: Context, intent: Intent, scheduler: TaskWorkScheduler, async: () -> BroadcastReceiver.PendingResult) {
        if (!accept(intent.action)) return
        val pending = async()
        val wakeLock = scheduler.acquireAlarmWakeLock(context)
        fun releaseAll() {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
            pending.finish()
        }
        try {
            val operation = scheduler.dispatchAlarm(context)
            operation.result.addListener({
                try {
                    operation.result.get()
                    AndroidAgentLogger.info("Task exact alarm delivered; expedited worker queued directly")
                } catch (failure: Exception) {
                    AndroidAgentLogger.warn("Task alarm dispatch failed: type=${failure.safeLogType()}")
                } finally {
                    releaseAll()
                }
            }, java.util.concurrent.Executor { it.run() })
        } catch (failure: Exception) {
            releaseAll()
            AndroidAgentLogger.warn("Task alarm dispatch failed: type=${failure.safeLogType()}")
        }
    }
}
