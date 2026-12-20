package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.device.toolCapabilities
import android.app.AlarmManager
import android.content.Context
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDeviceBridge
import io.github.mangi.nexo.core.HookTelemetryStore
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId

internal val ExactTaskAlarm = TaskDeadlineAlarm(AutomationDeadlineReceiver::class.java)

internal object TaskWakeupLadder : TaskWakeupController(ExactTaskAlarm, ::platformWakeupProbes) {
    @VisibleForTesting
    internal fun resetForTests() = clearLastPlan()
}

private fun platformWakeupProbes(context: Context): WakeupProbes {
    val app = context.applicationContext ?: context
    return WakeupProbes(
        isRootPrivilegedReady = {
            runCatching {
                NexoPrivilegedServerClient.default().currentHealth().isConnected ||
                    toolCapabilities.capture(app).rootAvailable
            }.getOrDefault(false)
        },
        isDozeWhitelisted = {
            runCatching {
                app.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(app.packageName) == true
            }.getOrDefault(false)
        },
        isHookKeepAliveReady = {
            runCatching {
                HookTelemetryStore.ensureLoaded(app)
                listOf(HookModuleId.ACCESSIBILITY_KEEP_ALIVE, HookModuleId.BREENO_TAKEOVER).any { id ->
                    val telemetry = HookTelemetryStore.get(id)
                    telemetry != null &&
                        telemetry.installedCount > 0 &&
                        !telemetry.circuitOpen &&
                        !telemetry.installIncompatible
                }
            }.getOrDefault(false)
        },
        canScheduleExactAlarms = {
            runCatching {
                app.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
            }.getOrDefault(false)
        },
        ensureDozeWhitelist = {
            runCatching {
                val bridge = PrivilegedDeviceBridge(
                    context = app,
                    rootAvailable = { toolCapabilities.capture(app).rootAvailable },
                )
                bridge.tryExecShell("dumpsys deviceidle whitelist +${app.packageName}", timeoutMs = 3_000L)?.ok == true
            }.getOrDefault(false)
        },
    )
}
