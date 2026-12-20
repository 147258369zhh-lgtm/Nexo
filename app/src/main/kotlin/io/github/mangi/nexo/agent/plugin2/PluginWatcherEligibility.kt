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
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.workflow.NotebookRecording

private const val MIN_BATTERY_PCT = 15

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
