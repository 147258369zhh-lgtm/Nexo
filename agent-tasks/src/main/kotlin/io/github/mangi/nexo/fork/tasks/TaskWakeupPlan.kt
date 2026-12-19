package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.JobWakeupTier
import org.json.JSONObject

data class TaskWakeupPlan(
    val tier: JobWakeupTier,
    val exactAlarmArmed: Boolean,
    val dozeWhitelisted: Boolean,
    val hookKeepAliveActive: Boolean,
    val rootPrivilegedReady: Boolean,
    val reason: String,
    val evaluatedAtMs: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("tier", tier.wireValue)
        .put("priorityOrder", tier.priorityOrder)
        .put("exactAlarmArmed", exactAlarmArmed)
        .put("dozeWhitelisted", dozeWhitelisted)
        .put("hookKeepAliveActive", hookKeepAliveActive)
        .put("rootPrivilegedReady", rootPrivilegedReady)
        .put("reason", reason)
        .put("evaluatedAtMs", evaluatedAtMs)
}

data class WakeupProbes(
    val isRootPrivilegedReady: () -> Boolean,
    val isDozeWhitelisted: () -> Boolean,
    val isHookKeepAliveReady: () -> Boolean,
    val canScheduleExactAlarms: () -> Boolean,
    val ensureDozeWhitelist: () -> Boolean = { false },
)

fun WakeupProbes.planAt(nowMs: Long): TaskWakeupPlan {
    val rootReady = runCatching { isRootPrivilegedReady() }.getOrDefault(false)
    val hookReady = runCatching { isHookKeepAliveReady() }.getOrDefault(false)
    val exactAlarm = runCatching { canScheduleExactAlarms() }.getOrDefault(false)
    val dozeWhitelisted = runCatching { isDozeWhitelisted() }.getOrDefault(false)

    return when {
        rootReady -> TaskWakeupPlan(
            tier = JobWakeupTier.TIER_1_ROOT_PRIVILEGED,
            exactAlarmArmed = exactAlarm,
            dozeWhitelisted = dozeWhitelisted,
            hookKeepAliveActive = hookReady,
            rootPrivilegedReady = true,
            reason = "Tier 1 Root/PrivilegedServer 就绪（支持 Doze 白名单与精准唤醒）",
            evaluatedAtMs = nowMs,
        )
        hookReady -> TaskWakeupPlan(
            tier = JobWakeupTier.TIER_2_HOOK_KEEPALIVE,
            exactAlarmArmed = exactAlarm,
            dozeWhitelisted = dozeWhitelisted,
            hookKeepAliveActive = true,
            rootPrivilegedReady = false,
            reason = "Tier 2 Hook 保活模块就绪（熔断器闭合）",
            evaluatedAtMs = nowMs,
        )
        exactAlarm -> TaskWakeupPlan(
            tier = JobWakeupTier.TIER_3_EXACT_ALARM,
            exactAlarmArmed = true,
            dozeWhitelisted = dozeWhitelisted,
            hookKeepAliveActive = false,
            rootPrivilegedReady = false,
            reason = "Tier 3 系统精准闹钟（setExactAndAllowWhileIdle）可用",
            evaluatedAtMs = nowMs,
        )
        else -> TaskWakeupPlan(
            tier = JobWakeupTier.TIER_4_WORKMANAGER_FALLBACK,
            exactAlarmArmed = false,
            dozeWhitelisted = dozeWhitelisted,
            hookKeepAliveActive = false,
            rootPrivilegedReady = false,
            reason = "Tier 4 WorkManager 定时与周期兜底（无精准闹钟/Hook/Root）",
            evaluatedAtMs = nowMs,
        )
    }
}
