package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

class McpWithCallCliBridgeHandler(
    private val delegate: CliBridgeHandler,
    private val mcpCaller: suspend (serverId: String, toolName: String, args: JSONObject) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "mcp"

    override fun commands(): List<CliBridgeCommand> = delegate.commands() + CliBridgeCommand(
        namespace = "mcp",
        action = "call",
        summary = "Invoke an enabled tool on a configured MCP server via PolicyEngine",
        effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
        policyRisk = PolicyRisk.EXTERNAL_EGRESS,
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action != "call") return delegate.handle(request)
        val rawServer = (request.args["server_id"] ?: request.args["server"] ?: request.args["id"] ?: request.positional.getOrNull(0)).orEmpty().trim()
        val serverId = rawServer.removePrefix("mcp:")
        val toolName = (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim()
        if (serverId.isBlank() || toolName.isBlank()) {
            return CliBridgeResponse.error("MISSING_ARGUMENT", "Usage: nexo mcp call <server_id> <tool> [--args <json>]")
        }
        val rawArgs = request.args["args"] ?: request.positional.getOrNull(2) ?: "{}"
        val argsJson = cliResult { JSONObject(rawArgs) }.getOrElse {
            return CliBridgeResponse.error("INVALID_ARGS_JSON", "--args must be a valid JSON object")
        }
        return cliResult {
            val result = mcpCaller(serverId, toolName, argsJson)
            val payload = JSONObject()
                .put("server_id", serverId)
                .put("tool", toolName)
                .put("result", result)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse {
            CliBridgeResponse.error("MCP_CALL_FAILED", "MCP tool call failed")
        }
    }
}
