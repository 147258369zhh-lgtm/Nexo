package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.cloud.CloudRequestLedger
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import org.json.JSONArray
import org.json.JSONObject

/** Private checkpoint v1. The fact ledger only references the suspended approval by id. */
object RunCheckpointCodec {
    fun directMediaFingerprint(request: AgentRuntimeWire.RunRequest): String = CloudRequestLedger.fingerprint(
        JSONObject()
            .put("subject", request.modelSessionId)
            .put("arguments", JSONObject(requireNotNull(request.directMediaArguments))),
    )

    internal fun encode(
        run: RunRequest,
        inputMessages: List<ConversationMessage>,
        omittedInputImages: Int,
        transcript: List<ConversationMessage>,
        context: AgentContextSnapshot?,
        pendingApproval: PendingApprovalRequest?,
        onDeviceOnly: Boolean,
        workflow: WorkflowRunPolicyEngine?,
        directMediaFingerprint: String?,
    ): String {
        val cleanContext=context?.copy(messages=AgentConversationCodec.decodeTranscript(
            AgentConversationCodec.encodeTranscriptForStorage(context.messages)))
        return JSONObject().put("format","nexo-runtime-checkpoint").put("schema_version",1)
            .put("run_id",run.runId.value)
            .put("effective_budget", run.budget.let { budget -> JSONObject()
                .put("soft_rounds", budget.softRounds).put("hard_rounds", budget.hardRounds)
                .put("soft_tool_calls", budget.softToolCalls).put("hard_tool_calls", budget.hardToolCalls)
                .put("soft_duration_ms", budget.softDurationMs).put("hard_duration_ms", budget.hardDurationMs)
                .put("cost_limit_micros", budget.costLimitMicros).put("cost_currency", budget.costCurrency) })
            .put("input",JSONArray(AgentConversationCodec.encodeTranscriptForStorage(inputMessages)))
            .put("omitted_input_images",omittedInputImages)
            .put("transcript",JSONArray(AgentConversationCodec.encodeTranscriptForStorage(transcript)))
            .put("context",cleanContext?.let { JSONObject(it.encode()) } ?: JSONObject.NULL)
            .apply {
                if (pendingApproval != null) {
                    put("on_device_only", onDeviceOnly)
                    put("pending_approval", JSONObject()
                        .put("approval_id", pendingApproval.approvalId)
                        .put("tool_name", pendingApproval.toolName)
                        .put("origin", pendingApproval.origin)
                        .put("risk_class", pendingApproval.riskClass)
                        .put("tool_call_id", pendingApproval.toolCallId ?: JSONObject.NULL)
                        .put("arguments_digest", pendingApproval.argumentsDigest)
                        .put("created_at_ms", pendingApproval.createdAtMs)
                        .put("expires_at_ms", pendingApproval.expiresAtMs)
                        .apply { directMediaFingerprint?.let { put("direct_media_fingerprint", it) } })
                    workflow?.takeIf { it.mode in setOf(RunMode.PLAN, RunMode.GOAL) }?.let { wp ->
                        put("workflow_resume", JSONObject()
                            .put("mode", wp.mode.name)
                            .put("suspended_run_id", run.runId.value)
                            .apply {
                                wp.activeGoalSnapshot()?.let { (gid, rev) ->
                                    put("active_goal_id", gid.value)
                                    put("active_goal_revision", rev)
                                }
                            })
                    }
                }
            }
            .toString()
    }
}
