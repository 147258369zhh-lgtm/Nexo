package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONObject

data class ToolInvocation(
    val callId: String,
    val toolName: String,
    val providerId: String,
    val model: String,
    val messagesJson: String,
    val hasLazyDiscovery: Boolean = false,
    val embeddedModel: Boolean = false,
    val operationId: String = "",
)

/** Host services required by the model turn. The host owns the invocation context. */
interface AgentLoopHost {
    val workflowPolicy: WorkflowRunPolicyEngine?
    fun recordModelAttempt(line: String)
    fun toolEffect(name: String, arguments: JSONObject): EffectClass
    suspend fun withToolInvocation(
        invocation: ToolInvocation,
        execute: suspend () -> AgentToolProtocol.ToolResult,
    ): AgentToolProtocol.ToolResult
}
