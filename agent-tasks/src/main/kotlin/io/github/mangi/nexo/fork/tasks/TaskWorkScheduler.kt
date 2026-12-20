package io.github.mangi.nexo.fork.tasks

import android.content.Context
import android.os.PowerManager
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequest
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator.Companion.MATCH_WINDOW
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Keeps a durable, updateable wake-up loop in WorkManager. */
class TaskWorkScheduler(
    private val worker: Class<out ListenableWorker>,
    private val deadlineWorker: Class<out ListenableWorker>,
    private val storage: (Context) -> AutomationEventStore,
    private val wakeup: TaskWakeupController,
    private val alarm: TaskDeadlineAlarm,
) {
    internal companion object {
        const val READY_DISPATCH = "ready_dispatch"
        private const val PERIODIC_WORK_NAME = "nexo_agent_task_tick"
        private const val CHECK_NOW_WORK_NAME = "nexo_agent_task_check_now"
        private const val NEXT_DEADLINE_WORK_NAME = "nexo_agent_task_next_deadline"
        private const val ALARM_DISPATCH_WORK_NAME = "nexo_agent_task_alarm_dispatch"
        private const val DEADLINE_TAG = "nexo_task_deadline_at:"
        private const val RECHECK_DELAY_MS = 15_000L
        private const val ALARM_WAKELOCK_TIMEOUT_MS = 30_000L
    }

    private val deadlineLock = Mutex()

    private val clockChangeLock = Mutex()

    fun ensureScheduled(context: Context) {
        val request = PeriodicWorkRequest.Builder(worker, 15, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun checkNow(context: Context): androidx.work.Operation {
        val request = OneTimeWorkRequest.Builder(worker)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        return WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            CHECK_NOW_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    /** A durable nudge with no dependency on an already running check-now chain. The
     * database claim, not WorkManager order, enforces the user-selected concurrency limit. */
    fun dispatchReady(context: Context, key: String): Operation = WorkManager.getInstance(context.applicationContext)
        .enqueueUniqueWork("nexo_agent_task_ready:$key", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequest.Builder(worker)
                .setInputData(workDataOf(READY_DISPATCH to true))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                .addTag("nexo_task_ready_dispatch")
                .build())

    /** Arm one OS alarm where granted, with a durable WorkManager fallback. */
    suspend fun refreshNextDeadline(context: Context): Unit = deadlineLock.withLock {
        val db = storage(context)
        val dao = db.tasks
        val now = System.currentTimeMillis()
        val nextMatchCheck = db.triggers.latestPendingMatch(now - MATCH_WINDOW, now)?.let { at ->
            nextPendingMatchCheck(now, at)
        }
        val queuedAt = if (dao.executingCount() < AgentTaskSchedulerSettings.maxConcurrentRuns(context)) dao.earliestQueuedAt() else null
        val nextCalendarAt = dao.earliestNextRunAt()
        // A stalled WorkManager query must not prevent the independent OS alarm / wakeup ladder from being armed.
        wakeup.armWakeup(context, nextCalendarAt?.takeIf { it > now })
        // Stable overdue marker: repeated refreshes must not postpone the same repair work.
        val missingLeaseAt = 0L.takeIf { dao.hasUnleasedExecutions() }
        val nextRunAt = listOfNotNull(nextCalendarAt, queuedAt, dao.earliestLeaseExpiry(), nextMatchCheck, missingLeaseAt).minOrNull()
        val manager = WorkManager.getInstance(context.applicationContext)
        val current = withContext(Dispatchers.IO) {
            manager.getWorkInfosForUniqueWork(NEXT_DEADLINE_WORK_NAME).get(5, TimeUnit.SECONDS)
                .filterNot { it.state.isFinished }
        }
        val unchanged = nextRunAt != null && current.any {
            it.state == androidx.work.WorkInfo.State.ENQUEUED && "$DEADLINE_TAG$nextRunAt" in it.tags
        }
        // Don't replace the same pending wake-up every time a periodic/event worker exits. This
        // also avoids tight deadline -> check-now -> deadline loops for overdue combination rows.
        val operation = when {
            nextRunAt == null -> manager.cancelUniqueWork(NEXT_DEADLINE_WORK_NAME)
            unchanged -> null
            else -> {
                val delay = if (nextRunAt <= now) RECHECK_DELAY_MS else max(0L, nextRunAt - System.currentTimeMillis())
                manager.enqueueUniqueWork(
                    NEXT_DEADLINE_WORK_NAME, ExistingWorkPolicy.REPLACE,
                    deadlineRequest(delay, "$DEADLINE_TAG$nextRunAt"),
                )
            }
        }
        if (operation != null) withContext(Dispatchers.IO) { operation.result.get(5, TimeUnit.SECONDS) }
    }

    /**
     * Dispatches an expedited the execution worker directly from an OS exact alarm, eliminating
     * the redundant `AgentTaskDeadlineWorker -> AgentTaskWorker` double-hop delay.
     */
    fun dispatchAlarm(context: Context): Operation = WorkManager.getInstance(context.applicationContext)
        .enqueueUniqueWork(
            ALARM_DISPATCH_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequest.Builder(worker)
                .setInputData(workDataOf(READY_DISPATCH to true))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                .addTag("nexo_task_alarm_dispatch")
                .build(),
        )

    private fun deadlineRequest(delay: Long, tag: String) = OneTimeWorkRequest.Builder(deadlineWorker)
        .apply {
            if (delay > 0L) {
                setInitialDelay(delay, TimeUnit.MILLISECONDS)
            } else {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .addTag(tag)
        .build()

    internal fun acquireAlarmWakeLock(context: Context): PowerManager.WakeLock? = runCatching {
        val pm = context.applicationContext.getSystemService(PowerManager::class.java) ?: return null
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nexo:automation_alarm_wakeup").apply {
            setReferenceCounted(false)
            acquire(ALARM_WAKELOCK_TIMEOUT_MS)
        }
    }.getOrNull()

    suspend fun rescheduleAfterClockChange(context: Context, wallClockChanged: Boolean): Unit =
        clockChangeLock.withLock {
            val dao = storage(context).tasks
            if (dao.executingCount() > 0) {
                // A wall-clock jump can make a live lease look expired. Update the calendar
                // alarm, but don't accelerate a fallback wake that runs lease recovery.
                alarm.sync(context, dao.earliestNextRunAt()?.takeIf { it > System.currentTimeMillis() })
                return@withLock
            }
            if (wallClockChanged) {
                val manager = WorkManager.getInstance(context)
                val pending = manager.getWorkInfosForUniqueWork(NEXT_DEADLINE_WORK_NAME)
                    .get(5, TimeUnit.SECONDS)
                // The epoch tag may still match, but the OS job's relative delay was armed
                // against the old clock. Invalidate only the pending deadline by ID.
                pending.filter { it.state == WorkInfo.State.ENQUEUED && deadlineWorker.name in it.tags }
                    .forEach { manager.cancelWorkById(it.id).result.get(5, TimeUnit.SECONDS) }
            }
            // Calendar rules retain their stored zone and cursor; normal missed-run policy
            // still handles any due slots. Never run a recovery tick from this broadcast.
            refreshNextDeadline(context)
        }

    fun signal(context: Context, type: AutomationTrigger, key: String, payload: JSONObject = JSONObject()) {
        val encoded = payload.toString()
        // WorkManager Data is limited to 10 KiB including the keys and metadata.
        if (encoded.length > 8192 || encoded.toByteArray().size > 8192) {
            AndroidAgentLogger.warn("Oversize automation event rejected: $type")
            return
        }
        val work = OneTimeWorkRequest.Builder(worker)
            .setInputData(workDataOf(
                "eventType" to type.name,
                "eventAt" to System.currentTimeMillis(),
                "eventKey" to key.take(200),
                "eventPayload" to encoded,
            ))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("automation-event-${type.name}-${eventDigest(key.toByteArray()).take(20)}", ExistingWorkPolicy.KEEP, work)
    }
}

internal fun nextPendingMatchCheck(now: Long, matchedAt: Long): Long =
    minOf((now / 60_000 + 1) * 60_000, matchedAt + MATCH_WINDOW + 1)
