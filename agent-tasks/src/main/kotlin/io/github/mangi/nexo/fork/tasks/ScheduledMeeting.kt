package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.meeting.MeetingTurnOutcome
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A scheduled meeting cannot recursively create new schedules or automations. */
internal suspend fun runScheduledMeeting(
    request: AgentTaskExecutionRequest,
    dispatch: suspend (String, String, AgentToolPolicy, Boolean, String) -> MeetingTurnOutcome,
): AgentTaskExecutionResult {
    val spec = AutomationSpec.parse(request.policyJson)
    val outcome = try {
        dispatch(
            request.targetId,
            request.resumePrompt(),
            AgentToolPolicy(spec.allowedTools, spec.disallowedTools + listOf("schedule_*", "automation_*")),
            spec.quietProgress,
            AgentTaskCoordinator.taskJobId(request.taskRunId),
        )
    } catch (stopped: kotlinx.coroutines.CancellationException) {
        // A room stop cancels its child owner; settle the still-active scheduled task now.
        // Cancellation of the worker/task itself must continue propagating to its owner.
        currentCoroutineContext().ensureActive()
        return AgentTaskExecutionResult.Failed("MEETING_STOPPED", "会议已停止，已保留完成结果；本次自动任务未继续执行")
    }
    return if (outcome == MeetingTurnOutcome.SUCCEEDED) {
        AgentTaskExecutionResult.Succeeded("meeting:${request.targetId}:${request.runtimeRunId}")
    } else {
        AgentTaskExecutionResult.Failed(
            code = "MEETING_RUN_FAILED",
            message = when (outcome) {
                MeetingTurnOutcome.PARTIAL -> "会议仅部分完成，成员任务或主持人汇总失败；请到会议室检查已保存结果"
                MeetingTurnOutcome.HANDLED -> "会议未完成有效分工或成员任务；请到会议室检查提示"
                else -> "会议室不存在、正忙或本轮执行失败；请到会议室检查"
            },
        )
    }
}
