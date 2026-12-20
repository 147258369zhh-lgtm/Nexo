package io.github.mangi.nexo.fork.tasks

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal object AutomationTriggers : AutomationTriggerEngine(
    storage = ::openAutomationStore,
    events = { AutomationEventIngress },
) {
    fun signal(context: Context, type: AutomationTrigger, key: String, payload: JSONObject = JSONObject()) =
        AgentTaskWorkScheduler.signal(context, type, key, payload)
}

internal open class AutomationSystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        when (action) {
            AutomationGeofences.ACTION_PROXIMITY_ALERT -> {
                ProactiveGeofenceHelper.handleProximityIntent(context, intent)
                return
            }
            DigestWorkScheduler.ACTION_DIGEST_ALARM -> {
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
                    AgentTaskWorkScheduler.rescheduleAfterClockChange(appContext, wallClockChanged = action == Intent.ACTION_TIME_CHANGED)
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
