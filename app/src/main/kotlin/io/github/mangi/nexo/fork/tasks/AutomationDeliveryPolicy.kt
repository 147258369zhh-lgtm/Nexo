package io.github.mangi.nexo.fork.tasks

/** 运行记录上的结果交付状态（agent_task_runs.delivery_state）。 */
internal object AutomationDeliveryState {
    const val NONE = "NONE"
    const val DELIVERED = "DELIVERED"
    const val NO_CHANGE = "NO_CHANGE"
    const val SILENT = "SILENT"
    const val NOT_REQUIRED = "NOT_REQUIRED"
    const val NOTIFIED_OFF = "NOTIFIED_OFF"
    const val RETRIED = "RETRIED"

    fun label(raw: String?): String = when (raw) {
        DELIVERED -> "已通知"
        NO_CHANGE -> "无变化，未通知"
        SILENT -> "静默归档"
        NOT_REQUIRED -> "无需通知"
        NOTIFIED_OFF -> "通知未开启"
        RETRIED -> "失败，等待重试"
        else -> ""
    }
}

internal enum class AutomationSuccessDelivery(val state: String, val notify: Boolean) {
    DELIVERED(AutomationDeliveryState.DELIVERED, true),
    NO_CHANGE(AutomationDeliveryState.NO_CHANGE, false),
    SILENT(AutomationDeliveryState.SILENT, false),
    NOTIFIED_OFF(AutomationDeliveryState.NOTIFIED_OFF, false),
}

/** 纯函数交付决策，便于单元测试覆盖。 */
internal object AutomationDeliveryPolicy {
    const val CONDITION_SKIPPED_REF = "condition_skipped"

    fun decideSuccess(
        deliveryMode: AutomationDeliveryMode,
        report: ScheduledTaskRunReport?,
        notificationsEnabled: Boolean,
    ): AutomationSuccessDelivery = when {
        deliveryMode == AutomationDeliveryMode.SILENT -> AutomationSuccessDelivery.SILENT
        deliveryMode == AutomationDeliveryMode.ON_CHANGE && report?.outcome == ScheduledTaskReportOutcome.NO_CHANGE ->
            AutomationSuccessDelivery.NO_CHANGE
        !notificationsEnabled -> AutomationSuccessDelivery.NOTIFIED_OFF
        else -> AutomationSuccessDelivery.DELIVERED
    }

    fun isConditionSkipped(resultRef: String?): Boolean = resultRef == CONDITION_SKIPPED_REF

    /** 将模型最终输出压缩成通知正文摘要；带代码块/标题标记时清理成单行。 */
    fun summarizeOutput(raw: String, fallback: String = "已完成执行"): String =
        raw.replace(Regex("```[\\s\\S]*?```"), " ")
            .replace(Regex("[#>*`]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(220)
            .ifBlank { fallback }

    fun notificationSummary(output: String, reportSummary: String?): String =
        reportSummary?.trim()?.takeIf { it.isNotEmpty() } ?: summarizeOutput(output)

    fun alertBody(message: String): String =
        message.replace(Regex("\\s+"), " ").trim().take(400).ifBlank { "执行失败，请打开自动任务查看详情" }
}
