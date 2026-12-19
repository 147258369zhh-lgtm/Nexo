package io.github.mangi.nexo.agent.memory

/** Shared idle policy for memory and skill consolidation; local inference has no network gate. */
object MaintenanceEligibility {
    private val budgetDenials = listOf(
        "RUN_BUDGET_EXCEEDED_",
        "RUN_SOFT_BUDGET_NOT_APPROVED_",
        "RUN_TOTAL_MODEL_REQUESTS_EXCEEDED",
        "MODEL_COST_",
    )

    /** A budget refusal is a yield: the source stays queued and does not spend an attempt. */
    fun isBudgetDenial(code: String?): Boolean =
        code != null && budgetDenials.any { code.startsWith(it) }

    fun evaluate(settings: MemoryAutomationSettings, embeddedLocal: Boolean, manual: Boolean, screenOn: Boolean,
        charging: Boolean, connected: Boolean, unmetered: Boolean, idleMs: Long, foreground: Boolean = false,
        budgetExhausted: Boolean = false, resourcesLimited: Boolean = false): String? {
        if (!manual) {
            if (!settings.idleEnabled) return "空闲整理已关闭"
            if (settings.chargingOnly && !charging) return "等待充电"
            if (settings.screenOffOnly && screenOn) return "等待熄屏"
            if (idleMs < settings.quietMinutes * 60_000L) return "等待空闲 ${settings.quietMinutes} 分钟"
            // Only embedded local models contend with foreground UI; remote extraction can run silently when no Agent run is active.
            if (embeddedLocal && foreground) return "应用在前台"
            if (budgetExhausted) return "今日学习额度已用完"
            if (resourcesLimited) return "等待设备资源释放"
        }
        if (!embeddedLocal) {
            if (!connected) return "等待可用网络"
            if (!manual && settings.unmeteredOnly && !unmetered) return "等待非计费网络"
        }
        return null
    }
}
