package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.runtime.AgentExternalArchivePayload
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.scheduledTaskSelfToolPolicy

/** Keep the routed model and resume prompt, but archive the original task input. */
internal fun AgentRuntimeWire.RunRequest.withScheduledArchive(
    request: AgentTaskExecutionRequest,
    spec: AutomationSpec,
): AgentRuntimeWire.RunRequest {
    val archiveKey = ScheduledTaskRunContext.archiveKey(request.definitionId, request.taskRunId, spec.sessionMode)
    val context = ScheduledTaskRunContext(
        taskId = request.definitionId,
        taskName = request.definitionTitle,
        runId = request.taskRunId,
        triggerSource = ScheduledTaskTriggerSource.fromRun(request.idempotencyKey, null),
        deliveryMode = spec.deliveryMode,
        sessionMode = spec.sessionMode,
        memo = request.memo,
        scheduledForAt = request.scheduledFor,
        startedAt = request.runStartedAt ?: System.currentTimeMillis(),
    )
    val archive = AgentExternalArchivePayload(
        userText = request.prompt,
        conversationKey = archiveKey,
        title = request.definitionTitle.ifBlank { "自动任务" },
        thinkingEnabled = config.effectiveReasoningEffort.enablesReasoning,
        reasoningEffort = config.effectiveReasoningEffort,
        adapterPayload = context.toAdapterPayload(),
    )
    return copy(
        handoff = AgentRuntimeWire.EntryHandoff(
            id = request.runtimeRunId,
            source = AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE,
            payload = archive.toJson(),
        ),
        modelSessionId = archiveKey,
        toolPolicy = scheduledTaskSelfToolPolicy(toolPolicy, context),
    )
}
