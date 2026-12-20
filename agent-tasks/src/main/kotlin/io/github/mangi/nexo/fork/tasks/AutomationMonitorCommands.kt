package io.github.mangi.nexo.fork.tasks

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.flow.MutableStateFlow

open class AutomationMonitorCommands(
    private val service: Class<out Service>,
    internal val logger: AgentLogger,
    private val fallback: (Context, String) -> Unit,
) {
    val running = MutableStateFlow(false)
    fun enabled(context: Context) = context.getSharedPreferences("automation-monitor", 0).getBoolean("enabled", false)
    @Synchronized fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("automation-monitor", 0).edit().putBoolean("enabled", enabled).apply()
        if (enabled) {
            try {
                check(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) { "请先开启通知权限" }
                context.startForegroundService(Intent(context, service))
            } catch (failure: Throwable) {
                context.getSharedPreferences("automation-monitor", 0).edit().putBoolean("enabled", false).apply()
                throw failure
            }
        } else {
            val intent = Intent(context, service).setAction("stop").putExtra("queued_stop", true)
            runCatching { context.startService(intent) }.onFailure { context.stopService(intent) }
        }
    }

    /** Auto-enables real-time monitoring when the user enables an event-driven task. */
    fun ensureEnabledForEventTriggers(context: Context): Boolean {
        if (enabled(context) && running.value) return true
        return runCatching {
            setEnabled(context, true)
            true
        }.onFailure { failure ->
            logger.warn(
                "AutomationMonitorService auto-enable deferred: type=${failure.safeLogType()}",
            )
        }.getOrDefault(false)
    }

    /**
     * Restores a user-enabled monitor after process death or reboot when Android permits it.
     * Falls back to immediate expedited WorkManager reconciliation if FGS start is rejected
     * on Android 12+ background boot.
     */
    fun restoreIfEnabled(context: Context) {
        if (!enabled(context)) return
        val started = runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm?.areNotificationsEnabled() != true) {
                logger.warn("AutomationMonitorService boot restore skipped: notifications disabled")
                return@runCatching false
            }
            context.startForegroundService(Intent(context, service))
            true
        }.onFailure { failure ->
            logger.warn(
                "AutomationMonitorService boot restore rejected; falling back to expedited WorkManager: type=${failure.safeLogType()}",
            )
        }.getOrDefault(false)
        if (!started) {
            runCatching {
                fallback(context, "boot-monitor-fallback")
            }.onFailure { failure ->
                logger.warn(
                    "AutomationMonitorService fallback WorkManager dispatch failed: type=${failure.safeLogType()}",
                )
            }
        }
    }
}
