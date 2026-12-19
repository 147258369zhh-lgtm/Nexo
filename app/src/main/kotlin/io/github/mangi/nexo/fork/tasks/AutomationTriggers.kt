package io.github.mangi.nexo.fork.tasks

import android.content.*
import androidx.work.*
import io.github.mangi.nexo.agent.skill.skillRevision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object AutomationTriggers : AutomationTriggerEngine(
    storage = ::openAutomationStore,
    events = { AutomationEventIngress },
) {
    internal const val MATCH_WINDOW = AgentTaskCoordinator.MATCH_WINDOW
    private val clockChangeLock = Mutex()
    // This is the scheduler's disposable wake-up, not a task execution chain.
    private const val NEXT_DEADLINE_WORK_NAME = "nexo_agent_task_next_deadline"

    internal suspend fun rescheduleAfterClockChange(context: Context, wallClockChanged: Boolean): Unit =
        clockChangeLock.withLock {
            val dao = AgentTaskDatabase.get(context).agentTaskDao()
            if (dao.executingCount() > 0) {
                // A wall-clock jump can make a live lease look expired. Update the calendar
                // alarm, but don't accelerate a fallback wake that runs lease recovery.
                ExactTaskAlarm.sync(context, dao.earliestNextRunAt()?.takeIf { it > System.currentTimeMillis() })
                return@withLock
            }
            if (wallClockChanged) {
                val manager = WorkManager.getInstance(context)
                val pending = manager.getWorkInfosForUniqueWork(NEXT_DEADLINE_WORK_NAME)
                    .get(5, TimeUnit.SECONDS)
                // The epoch tag may still match, but the OS job's relative delay was armed
                // against the old clock. Invalidate only the pending deadline by ID.
                pending.filter { it.state == WorkInfo.State.ENQUEUED && AgentTaskDeadlineWorker::class.java.name in it.tags }
                    .forEach { manager.cancelWorkById(it.id).result.get(5, TimeUnit.SECONDS) }
            }
            // Calendar rules retain their stored zone and cursor; normal missed-run policy
            // still handles any due slots. Never run a recovery tick from this broadcast.
            AgentTaskWorkScheduler.refreshNextDeadline(context)
        }

    fun signal(context: Context, type: AutomationTrigger, key: String, payload: JSONObject = JSONObject()) {
        val encoded = payload.toString()
        // WorkManager Data is limited to 10 KiB including the keys and metadata.
        if (encoded.length > 8192 || encoded.toByteArray().size > 8192) {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("Oversize automation event rejected: $type")
            return
        }
        val work = OneTimeWorkRequestBuilder<AgentTaskWorker>()
            .setInputData(workDataOf(
                "eventType" to type.name,
                "eventAt" to System.currentTimeMillis(),
                "eventKey" to key.take(200),
                "eventPayload" to encoded,
            ))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("automation-event-${type.name}-${skillRevision(key.toByteArray()).take(20)}", ExistingWorkPolicy.KEEP, work)
    }
}

internal open class AutomationSystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        when (action) {
            ProactiveGeofenceHelper.ACTION_PROXIMITY_ALERT -> {
                ProactiveGeofenceHelper.handleProximityIntent(context, intent)
                return
            }
            ProactiveDigestScheduler.ACTION_DIGEST_ALARM -> {
                ProactiveDigestScheduler.triggerImmediateScan(context, manual = false)
                ProactiveDigestScheduler.sync(context)
                return
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                AgentTaskWorkScheduler.ensureScheduled(context)
                ProactiveDigestScheduler.sync(context)
                AutomationMonitorService.restoreIfEnabled(context)
                AutomationTriggers.signal(context, AutomationTrigger.BOOT, "boot:${android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", 0)}")
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                ProactiveDigestScheduler.sync(context)
            }
            else -> return
        }
        val appContext = context.applicationContext
        val pending = goAsync()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
                    AutomationTriggers.rescheduleAfterClockChange(appContext, wallClockChanged = action == Intent.ACTION_TIME_CHANGED)
                } else {
                    AgentTaskWorkScheduler.refreshNextDeadline(appContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Task deadline restore failed: type=${failure.javaClass.simpleName}")
            } finally { pending.finish() }
        }
    }
}
