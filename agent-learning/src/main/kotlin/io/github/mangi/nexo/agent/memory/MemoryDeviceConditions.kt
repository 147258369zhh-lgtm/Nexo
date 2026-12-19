package io.github.mangi.nexo.agent.memory

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager

fun MaintenanceEligibility.deviceReason(
    context: Context,
    settings: MemoryAutomationSettings,
    embeddedLocal: Boolean,
    manual: Boolean,
    visible: Boolean,
    now: Long,
    budgetExhausted: Boolean,
): String? {
    val power = context.getSystemService(PowerManager::class.java)
    if ((power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE) return "等待设备降温"
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val charging = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) in setOf(BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL)
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val network = cm?.getNetworkCapabilities(cm.activeNetwork)
    val memory = ActivityManager.MemoryInfo()
    context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
    return evaluate(settings, embeddedLocal, manual, power?.isInteractive == true,
        charging, network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
        network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
        now - MemoryAutomationSettingsStore.lastActivity(context),
        foreground = visible, budgetExhausted = budgetExhausted,
        resourcesLimited = memory.lowMemory || power?.isPowerSaveMode == true ||
            (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE)
}
