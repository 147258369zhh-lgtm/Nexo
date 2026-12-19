package io.github.mangi.nexo.fork.tasks

import android.app.AlarmManager
import android.content.Context
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDeviceBridge
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.core.HookTelemetryStore
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.kernel.api.JobWakeupTier

/**
 * 4-tier screen-off background wakeup ladder:
 *
 * - **Tier 1** (`TIER_1_ROOT_PRIVILEGED`): Root / PrivilegedServer (Doze whitelist + exact alarm)
 * - **Tier 2** (`TIER_2_HOOK_KEEPALIVE`): Built-in Hook (`ACCESSIBILITY_KEEP_ALIVE` / `BREENO_TAKEOVER`, circuit closed + exact alarm)
 * - **Tier 3** (`TIER_3_EXACT_ALARM`): `AlarmManager.setExactAndAllowWhileIdle`
 * - **Tier 4** (`TIER_4_WORKMANAGER_FALLBACK`): WorkManager deadline + periodic fallback
 */
internal object TaskWakeupLadder {
    @Volatile
    private var lastResolvedPlan: TaskWakeupPlan? = null

    fun defaultProbes(context: Context): WakeupProbes {
        val app = context.applicationContext ?: context
        return WakeupProbes(
            isRootPrivilegedReady = {
                runCatching {
                    NexoPrivilegedServerClient.default().currentHealth().isConnected ||
                        AgentToolCapabilities.capture(app).rootAvailable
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
                        rootAvailable = { AgentToolCapabilities.capture(app).rootAvailable },
                    )
                    bridge.tryExecShell("dumpsys deviceidle whitelist +${app.packageName}", timeoutMs = 3_000L)?.ok == true
                }.getOrDefault(false)
            },
        )
    }

    fun resolve(
        context: Context,
        probes: WakeupProbes = defaultProbes(context),
        nowMs: Long = System.currentTimeMillis(),
    ): TaskWakeupPlan {
        val plan = probes.planAt(nowMs)
        lastResolvedPlan = plan
        return plan
    }

    fun armWakeup(
        context: Context,
        nextEpochMs: Long?,
        probes: WakeupProbes = defaultProbes(context),
        alarmSyncer: (Context, Long?) -> Unit = ExactTaskAlarm::sync,
        nowMs: Long = System.currentTimeMillis(),
    ): TaskWakeupPlan {
        var plan = resolve(context, probes, nowMs)
        if (plan.tier == JobWakeupTier.TIER_1_ROOT_PRIVILEGED && !plan.dozeWhitelisted && nextEpochMs != null) {
            val whitelisted = runCatching { probes.ensureDozeWhitelist() }.getOrDefault(false)
            if (whitelisted) {
                plan = plan.copy(dozeWhitelisted = true)
            }
        }
        if (plan.tier != JobWakeupTier.TIER_4_WORKMANAGER_FALLBACK) {
            alarmSyncer(context, nextEpochMs)
            plan = plan.copy(exactAlarmArmed = nextEpochMs != null && plan.exactAlarmArmed)
        } else {
            alarmSyncer(context, null)
            plan = plan.copy(exactAlarmArmed = false)
        }
        lastResolvedPlan = plan
        return plan
    }

    fun lastPlan(): TaskWakeupPlan? = lastResolvedPlan

    fun inspectHealth(context: Context): AutomationWakeupHealth {
        val app = context.applicationContext ?: context
        val canExact = runCatching {
            app.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
        }.getOrDefault(false)
        val dozeWhitelisted = runCatching {
            app.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(app.packageName) == true
        }.getOrDefault(false)
        val notificationsEnabled = runCatching {
            app.getSystemService(android.app.NotificationManager::class.java)?.areNotificationsEnabled() == true
        }.getOrDefault(false)
        return AutomationWakeupHealth(
            canScheduleExactAlarms = canExact,
            isIgnoringBatteryOptimizations = dozeWhitelisted,
            notificationsEnabled = notificationsEnabled,
        )
    }

    @VisibleForTesting
    internal fun resetForTests() {
        lastResolvedPlan = null
    }
}

internal data class AutomationWakeupHealth(
    val canScheduleExactAlarms: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val notificationsEnabled: Boolean,
) {
    val missingExactAlarm: Boolean get() = !canScheduleExactAlarms
    val missingBatteryWhitelist: Boolean get() = !isIgnoringBatteryOptimizations
    val needsAttention: Boolean get() = missingExactAlarm || missingBatteryWhitelist
}
