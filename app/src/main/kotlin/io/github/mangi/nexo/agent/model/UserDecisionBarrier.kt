package io.github.mangi.nexo.agent.model

import org.json.JSONObject

/** Interprets the local decision tool's receipt for the model turn. */
internal object UserDecisionBarrier {
    const val TOOL_NAME = "request_user_input"

    fun isUnanswered(call: AgentToolProtocol.ToolCall, result: AgentToolProtocol.ToolResult): Boolean =
        call.name == TOOL_NAME && runCatching { JSONObject(result.content).optString("status") }
            .getOrNull() in setOf("declined", "cancelled", "timed_out")
}
