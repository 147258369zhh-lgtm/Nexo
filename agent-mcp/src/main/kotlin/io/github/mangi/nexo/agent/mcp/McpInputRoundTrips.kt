package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import org.json.JSONObject

/** Only the trusted host can bind a protocol session to a tool invocation. */
interface McpRequestRecovery {
    val inputSchemaJson: String
    fun begin(method: String, base: JSONObject, result: JSONObject): McpContinuationSession?
    fun withInput(session: McpContinuationSession, id: String, action: () -> JSONObject): JSONObject
}

object McpInputRoundTrips {
    fun capabilities(enabled: Boolean): JSONObject = if (enabled) JSONObject().put("elicitation", JSONObject().put("form", JSONObject())) else JSONObject()

    fun complete(initial: JSONObject, baseParams: JSONObject, handler: ((JSONObject) -> JSONObject)?,
        recovery: McpRequestRecovery? = null, method: String = "tools/call", checkDispatch: () -> Unit = {},
        send: (JSONObject) -> JSONObject): JSONObject {
        var result = initial
        RunExecutionScope.current()?.throwIfStopped()
        var session = recovery?.begin(method, baseParams, initial)
        repeat(8) {
            if (result.optString("resultType") != "input_required") return result
            RunExecutionScope.current()?.throwIfStopped()
            val requests = result.optJSONObject("inputRequests")
            require(requests != null || result.has("requestState")) { "MCP_INPUT_REQUIRED_INVALID" }
            require(requests == null || requests.length() <= 8) { "MCP_INPUT_REQUEST_LIMIT" }
            val responses = JSONObject()
            requests?.keys()?.asSequence()?.toList()?.forEach { id ->
                RunExecutionScope.current()?.throwIfStopped()
                require(id.length in 1..200)
                val request = requests.getJSONObject(id)
                require(request.optString("method") == "elicitation/create") { "MCP_INPUT_METHOD_UNSUPPORTED" }
                val callback = handler ?: error("MCP_INPUT_RUN_CONTEXT_REQUIRED")
                val current = session
                val response = current?.response(id) ?: if (current != null) checkNotNull(recovery).withInput(current, id) {
                    callback(request.optJSONObject("params") ?: JSONObject())
                } else callback(request.optJSONObject("params") ?: JSONObject())
                RunExecutionScope.current()?.throwIfStopped()
                current?.saveResponse(id, response)
                responses.put(id, response)
            }
            val retry = JSONObject(baseParams.toString())
            if (requests != null) retry.put("inputResponses", responses)
            if (result.has("requestState")) {
                val opaque = result.get("requestState")
                require(opaque is String && opaque.length <= 1024 * 1024) { "MCP_REQUEST_STATE_INVALID" }
                retry.put("requestState", opaque)
            }
            RunExecutionScope.current()?.throwIfStopped()
            session?.ready(retry)
            RunExecutionScope.current()?.throwIfStopped()
            checkDispatch()
            RunExecutionScope.current()?.throwIfStopped()
            session?.dispatched() // Durable dispatch precedes the wire send; unknown outcome is never replayed.
            result = send(retry)
            session?.received(result)
            RunExecutionScope.current()?.throwIfStopped()
            if (result.optString("resultType") == "input_required") {
                if (result.optString("requestState").isEmpty()) { session?.unrecoverable("MCP_OPAQUE_STATE_REQUIRED"); session = null }
                else if (session == null) session = recovery?.begin(method, baseParams, result)
            }
        }
        if (result.optString("resultType") != "input_required") return result
        error("MCP_INPUT_ROUND_TRIP_LIMIT")
    }

    fun reverseReply(message: JSONObject, handler: ((JSONObject) -> JSONObject)?, version: String?): JSONObject {
        val id = message.opt("id")
        require(id is Number || id is String && id.length <= 200) { "MCP_REVERSE_ID_INVALID" }
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", id)
        if (message.optString("method") != "elicitation/create" || handler == null || version != McpProtocolMode.LEGACY) {
            return reply.put("error", JSONObject().put("code", -32601).put("message", "Client request method is not supported"))
        }
        RunExecutionScope.current()?.throwIfStopped()
        return try {
            val response = handler(message.optJSONObject("params") ?: JSONObject())
            RunExecutionScope.current()?.throwIfStopped()
            reply.put("result", response)
        } catch (failure: Exception) {
            if (failure is RunStopSignal || failure is kotlinx.coroutines.CancellationException) throw failure
            RunExecutionScope.current()?.throwIfStopped()
            reply.put("error", JSONObject().put("code", -32602).put("message", "Elicitation schema or answer is not supported"))
        }
    }
}
