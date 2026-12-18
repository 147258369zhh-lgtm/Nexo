package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.capability.ToolEffectResolver
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.NexoExecutionIds
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONObject

/** Host adapter binding [WorkflowRunPolicyEngine] to [ToolEffectResolver], [NexoExecutionIds], and [AgentEvent]. */
internal class WorkflowRunPolicy(
    mode: RunMode,
    runId: String,
    scope: String,
    reviewOnly: Boolean,
    resumeAllowed: Boolean = false,
    allowAutoEscalation: Boolean = false,
    requirePlanReview: Boolean = false,
    snapshot: () -> WorkflowSnapshot,
) : WorkflowRunPolicyEngine(
    mode = mode,
    runId = runId,
    scope = scope,
    reviewOnly = reviewOnly,
    resumeAllowed = resumeAllowed,
    allowAutoEscalation = allowAutoEscalation,
    requirePlanReview = requirePlanReview,
    snapshot = snapshot,
    readOnlyPolicy = AppToolReadOnlyPolicy,
    toolExecutionId = { rid, round, callId -> NexoExecutionIds.tool(rid, round, callId) },
) {
    val coordinator: WorkflowCoordinator?
        get() = policyCoordinator as? WorkflowCoordinator

    fun bind(owner: WorkflowCoordinator) = bindCoordinator(owner)

    fun observe(
        event: AgentEvent.ToolFinished,
        arguments: String = "",
        rawResult: String = "",
        verifiedResult: Boolean = true,
    ) = observeTool(
        observation = WorkflowToolObservation(
            toolCallId = event.toolCallId,
            round = event.round,
            name = event.name,
            success = event.success,
            effectUnknown = event.effectUnknown,
            failureCode = event.failureCode,
        ),
        arguments = arguments,
        rawResult = rawResult,
        verifiedResult = verifiedResult,
    )

    companion object {
        fun reviewOnly(prompt: String): Boolean = WorkflowIntent.reviewOnly(prompt)
        fun requiresReview(prompt: String): Boolean = WorkflowIntent.requiresReview(prompt)
    }
}

private object AppToolReadOnlyPolicy : WorkflowToolReadOnlyPolicy {
    override val workflowReadActions: Set<String>
        get() = ToolEffectResolver.WORKFLOW_READ_ACTIONS

    override fun isVisibleInReadOnlyStage(
        toolId: String,
        descriptor: ToolDescriptor?,
        allowWorkflowTools: Boolean,
        allowSubagent: Boolean,
    ): Boolean = ToolEffectResolver.isVisibleInReadOnlyStage(toolId, descriptor, allowWorkflowTools, allowSubagent)

    override fun isProvenReadOnlyCall(
        toolId: String,
        arguments: JSONObject,
        descriptor: ToolDescriptor?,
        allowFixedTerminalRead: Boolean,
    ): Boolean = ToolEffectResolver.isProvenReadOnlyCall(toolId, arguments, descriptor, allowFixedTerminalRead)
}
