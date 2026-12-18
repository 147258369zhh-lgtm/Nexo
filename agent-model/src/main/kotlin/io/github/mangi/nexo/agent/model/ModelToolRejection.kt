package io.github.mangi.nexo.agent.model

import org.json.JSONObject

/** Builds deterministic, non-success tool receipts for calls the model loop must refuse. */
object ModelToolRejection {
    fun result(call: AgentToolProtocol.ToolCall, code: String, message: String): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
            sensitive = AgentSensitiveToolPolicy.isSensitive(call.name),
        )
}
