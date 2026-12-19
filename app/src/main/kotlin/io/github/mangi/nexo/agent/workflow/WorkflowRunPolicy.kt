package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.runtime.NexoExecutionIds
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunMode

/** Use the same tool visibility rules and execution IDs as the runtime recorder. */
internal fun WorkflowRunPolicy(
    mode: RunMode,
    runId: String,
    scope: String,
    reviewOnly: Boolean,
    resumeAllowed: Boolean = false,
    allowAutoEscalation: Boolean = false,
    requirePlanReview: Boolean = false,
    snapshot: () -> WorkflowSnapshot,
) = WorkflowRunPolicyEngine(
    mode = mode,
    runId = runId,
    scope = scope,
    reviewOnly = reviewOnly,
    resumeAllowed = resumeAllowed,
    allowAutoEscalation = allowAutoEscalation,
    requirePlanReview = requirePlanReview,
    snapshot = snapshot,
    readOnlyPolicy = NexoToolDescriptors.effects,
    toolExecutionId = { rid, round, callId -> NexoExecutionIds.tool(rid, round, callId) },
)
