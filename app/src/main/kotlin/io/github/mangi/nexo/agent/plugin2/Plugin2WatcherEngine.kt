package io.github.mangi.nexo.agent.plugin2

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import io.github.mangi.nexo.agent.memory.AppForegroundState
import io.github.mangi.nexo.agent.memory.MaintenanceEligibility
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettings
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.workflow.NotebookRecording
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Executes enabled Plugin 2.0 `watchers` with [MaintenanceEligibility] gating, per-watcher cooldown
 * (>= 15 min), hard timeout cap, atomic JSON snapshot persistence, and [Plugin2ProactiveProposalEmitter].
 */
internal class Plugin2WatcherEngine(
    appContext: Context,
    private val store: Plugin2Store,
    snapshotFile: File = File(store.rootDir, SNAPSHOT_FILE_NAME),
    handlerInvoker: suspend (record: Plugin2Record, handler: String, args: JSONObject) -> JSONObject,
    appendLog: (pluginId: String, level: String, message: String) -> Unit = { _, _, _ -> },
    private val eligibilityCheck: (manual: Boolean) -> String? = { manual -> defaultWatcherEligibility(appContext, manual) },
    watcherTimeoutMs: Long = DEFAULT_WATCHER_TIMEOUT_MS,
    clockMs: () -> Long = System::currentTimeMillis,
) : Plugin2WatcherRuntime(snapshotFile, handlerInvoker, appendLog, watcherTimeoutMs, clockMs, { globalProposalEmitter }) {
    suspend fun runDueWatchers(
        eventFilter: String? = null,
        force: Boolean = false,
        pluginIdFilter: String? = null,
    ): List<Plugin2WatcherRunOutcome> = withContext(Dispatchers.IO + RuntimeInvocationScope.coroutineContext()) {
        if (store.isSafeMode() || RuntimeInvocationScope.controller?.isOnDeviceOnly == true) return@withContext emptyList()
        eligibilityCheck(force)?.let { reason ->
            return@withContext listOf(Plugin2WatcherRunOutcome(pluginIdFilter ?: "*", "*", true, skippedReason = reason))
        }
        val candidates = if (!pluginIdFilter.isNullOrBlank()) {
            listOfNotNull(store.findRecord(pluginIdFilter)?.takeIf { it.isOperational(false) })
        } else {
            store.listOperational()
        }
        buildList {
            for (record in candidates) {
                if (record.manifest.runtime == null || record.manifest.watchers.isEmpty()) continue
                record.manifest.watchers
                    .filter { eventFilter == null || matchesEvent(it, eventFilter) }
                    .forEach { watcher ->
                        add(executeWatcher(record, watcher, eventFilter ?: watcher.event ?: "schedule", JSONObject(), force))
                    }
            }
        }
    }

    suspend fun runWatcher(
        pluginId: String,
        watcherId: String,
        triggerEvent: String = "manual",
        force: Boolean = true,
    ): Plugin2WatcherRunOutcome = withContext(Dispatchers.IO + RuntimeInvocationScope.coroutineContext()) {
        if (store.isSafeMode()) return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, false, error = "PLUGIN2_SAFE_MODE")
        val record = store.findRecord(pluginId)?.takeIf { it.isOperational(false) }
            ?: return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, false, error = "PLUGIN2_NOT_OPERATIONAL")
        val watcher = record.manifest.watchers.firstOrNull { it.id == watcherId }
            ?: return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, false, error = "WATCHER_NOT_FOUND")
        eligibilityCheck(force)?.let { reason ->
            return@withContext Plugin2WatcherRunOutcome(pluginId, watcherId, true, skippedReason = reason)
        }
        executeWatcher(record, watcher, triggerEvent, JSONObject(), force)
    }

    suspend fun dispatchEventWatchers(
        event: String,
        payload: JSONObject = JSONObject(),
        recipientPluginId: String? = null,
    ): List<Plugin2WatcherRunOutcome> = withContext(Dispatchers.IO + RuntimeInvocationScope.coroutineContext()) {
        if (store.isSafeMode() || RuntimeInvocationScope.controller?.isOnDeviceOnly == true) return@withContext emptyList()
        if (eligibilityCheck(false) != null) return@withContext emptyList()
        val candidates = if (!recipientPluginId.isNullOrBlank()) {
            listOfNotNull(store.findRecord(recipientPluginId)?.takeIf { it.isOperational(false) })
        } else {
            store.listOperational()
        }
        buildList {
            for (record in candidates) {
                if (record.manifest.runtime == null || record.manifest.watchers.isEmpty()) continue
                record.manifest.watchers.filter { matchesEvent(it, event) }.forEach { watcher ->
                    add(executeWatcher(record, watcher, event, payload, force = false))
                }
            }
        }
    }

    companion object {
        private const val SNAPSHOT_FILE_NAME = "watcher_snapshots.json"
        private const val DEFAULT_WATCHER_TIMEOUT_MS = 20_000L
        private const val MIN_BATTERY_PCT = 15

        @Volatile
        var globalProposalEmitter: Plugin2ProactiveProposalEmitter? = null

        internal fun defaultWatcherEligibility(context: Context, manual: Boolean): String? {
            if (MemoryAutomationCapture.activeRuns.get() > 0) return "等待 Agent 任务完成"
            if (runCatching { NotebookRecording.state.value.active }.getOrDefault(false) ||
                runCatching { LocalSpeechRuntime.hasActiveAudio() }.getOrDefault(false)
            ) return "等待录音或语音处理结束"
            val power = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
            val thermalSevere = (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE
            if (thermalSevere) return "等待设备降温"
            if (manual) return null

            val mem = ActivityManager.MemoryInfo()
            runCatching { context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem) }
            val bat = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
            val status = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.takeIf { it > 0 } ?: 100
            if (!charging && level >= 0 && (level * 100) / scale < MIN_BATTERY_PCT) return "低电量暂停刷新"

            return MaintenanceEligibility.evaluate(
                settings = MemoryAutomationSettings(idleEnabled = true, chargingOnly = false, screenOffOnly = false, unmeteredOnly = false, quietMinutes = 0),
                embeddedLocal = true, manual = false, screenOn = power?.isInteractive == true, charging = charging,
                connected = true, unmetered = true, idleMs = 60_000L, foreground = AppForegroundState.isVisible,
                budgetExhausted = false, resourcesLimited = mem.lowMemory || power?.isPowerSaveMode == true || thermalSevere,
            )
        }
    }
}
