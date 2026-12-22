package io.github.mangi.nexo.fork.tasks

import android.util.Log

/**
 * 纯 AI 自动任务的终态交付：写交付状态、发送结果通知或失败告警。
 * 所有入口都以 [AgentTaskDao.claimDeliveryState] 抢占去重，恢复、对账、重试路径不会重复提醒。
 */
internal class AutomationDelivery(
    private val dao: AgentTaskDao,
    private val notifier: AutomationDeliveryNotifier,
) : TaskResultDelivery {
    private data class Target(
        val run: AgentTaskRunEntity,
        val definition: AgentTaskDefinitionEntity,
        val spec: AutomationSpec,
    )

    private suspend fun pureAiTarget(runId: String): Target? {
        val run = dao.run(runId) ?: return null
        val definition = dao.definition(run.definitionId) ?: return null
        if (definition.runKind != AgentTaskRunKind.CHAT && definition.runKind != AgentTaskRunKind.MAINTENANCE) return null
        val spec = runCatching { AutomationSpec.parse(definition.policyJson) }.getOrElse {
            Log.e("AutomationDelivery", "Unable to parse task delivery policy", it)
            return null
        }
        if (spec.steps.isNotEmpty()) return null
        return Target(run, definition, spec)
    }

    override suspend fun onSucceeded(runId: String, runtimeRunId: String, result: AgentTaskExecutionResult.Succeeded) {
        val target = pureAiTarget(runId) ?: return
        if (AutomationDeliveryPolicy.isConditionSkipped(result.resultRef)) {
            dao.claimDeliveryState(runId, AutomationDeliveryState.NOT_REQUIRED)
            ScheduledTaskRunReportRegistry.clear(runtimeRunId)
            return
        }
        val report = ScheduledTaskRunReportRegistry.peek(runtimeRunId)
        val enabled = notifier.areNotificationsEnabled()
        val decision = AutomationDeliveryPolicy.decideSuccess(target.spec.deliveryMode, report, enabled)
        if (dao.claimDeliveryState(runId, decision.state) != 1) return
        ScheduledTaskRunReportRegistry.clear(runtimeRunId)
        if (!decision.notify) return
        val summary = AutomationDeliveryPolicy.notificationSummary(result.output, report?.summary)
        val archiveKey = ScheduledTaskRunContext.archiveKey(target.definition.id, runId, target.spec.sessionMode)
        if (notifier.notifyResult(target.definition.id, runId, target.definition.title, summary, archiveKey)) {
            dao.setNotified(runId, true)
        } else {
            Log.w("AutomationDelivery", "Task notification was not posted for run $runId")
        }
    }

    override suspend fun onFailed(
        runId: String,
        runtimeRunId: String,
        code: String,
        message: String,
        retryQueued: Boolean,
    ) {
        ScheduledTaskRunReportRegistry.clear(runtimeRunId)
        val target = pureAiTarget(runId) ?: return
        if (retryQueued) {
            dao.claimDeliveryState(runId, AutomationDeliveryState.RETRIED)
            return
        }
        deliverFailure(target, runId, code, message)
    }

    /** 运行超时/中断/结果未确认后最终落为 FAILED 的失败提醒。 */
    override suspend fun onInterrupted(runId: String, runtimeRunId: String, code: String, message: String) {
        ScheduledTaskRunReportRegistry.clear(runtimeRunId)
        val target = pureAiTarget(runId) ?: return
        deliverFailure(target, runId, code, message)
    }

    /** 用户取消或条件跳过：无需通知，只记录交付状态。 */
    override suspend fun onSkipped(runId: String) {
        pureAiTarget(runId) ?: return
        dao.claimDeliveryState(runId, AutomationDeliveryState.NOT_REQUIRED)
    }

    /** 后台租约恢复直接落为 FAILED 的运行统一补发告警。 */
    override suspend fun deliverPendingAlerts() {
        for (run in dao.pendingDeliveryRuns()) {
            val target = pureAiTarget(run.id)
            if (target == null) {
                dao.claimDeliveryState(run.id, AutomationDeliveryState.NOT_REQUIRED)
                continue
            }
            deliverFailure(target, run.id, run.errorCode, run.errorMessage)
        }
    }

    private suspend fun deliverFailure(target: Target, runId: String, code: String?, message: String?) {
        val enabled = notifier.areNotificationsEnabled()
        val state = if (enabled) AutomationDeliveryState.DELIVERED else AutomationDeliveryState.NOTIFIED_OFF
        if (dao.claimDeliveryState(runId, state) != 1) return
        if (!enabled) return
        val raw = listOfNotNull(
            message?.trim()?.takeIf { it.isNotEmpty() },
            code?.trim()?.takeIf { it.isNotEmpty() }?.let { "错误码：$it" },
        ).joinToString("\n")
        val body = AutomationDeliveryPolicy.alertBody(raw)
        if (notifier.notifyFailure(target.definition.id, target.definition.title, body)) {
            dao.setNotified(runId, true)
        } else {
            Log.w("AutomationDelivery", "Task notification was not posted for run $runId")
        }
    }
}
