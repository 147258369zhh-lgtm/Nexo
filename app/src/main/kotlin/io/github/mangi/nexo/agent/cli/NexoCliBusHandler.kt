package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.ApiToolExecutor
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.ConnectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class BusCliBridgeHandler(
    private val context: Context? = null,
    private val registrationsProvider: (suspend () -> List<UnifiedCapabilityRegistration>)? = null,
    private val callExecutor: (suspend (registrationId: String, tool: String, args: JSONObject, request: CliBridgeRequest) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "bus"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("bus", "list", "List all unified capability bus registrations (Mail, CloudDrive, OpenAPI, MCP, Connectors, Plugins)", EffectClass.READ),
        CliBridgeCommand(
            namespace = "bus",
            action = "call",
            summary = "Invoke a configured capability bus tool (Mail, CloudDrive, OpenAPI, MCP, Connector, Plugin) via PolicyEngine",
            effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
            policyRisk = PolicyRisk.EXTERNAL_EGRESS,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> handleList(request)
        "call" -> handleCall(request)
        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported bus action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun handleList(request: CliBridgeRequest): CliBridgeResponse {
        val kindRaw = request.args["kind"]?.trim().orEmpty()
        val kindFilter = if (kindRaw.isNotEmpty()) {
            CapabilityBusKind.fromWireValue(kindRaw)
                ?: return CliBridgeResponse.error("INVALID_BUS_KIND", "Unknown capability bus kind: $kindRaw")
        } else null
        val readyOnly = request.args["ready_only"].equals("true", ignoreCase = true) ||
            request.args["ready-only"].equals("true", ignoreCase = true)
        val query = (request.args["query"] ?: request.positional.firstOrNull().orEmpty()).trim()
        return runCatching {
            val all = loadRegistrations()
            val filtered = all
                .filter { kindFilter == null || it.kind == kindFilter }
                .filter { !readyOnly || it.readyForDispatch }
                .filter { reg ->
                    query.isEmpty() ||
                        listOf(reg.registrationId, reg.displayName, reg.namespace, reg.kind.wireValue)
                            .any { it.contains(query, ignoreCase = true) } ||
                        reg.toolIds.any { it.contains(query, ignoreCase = true) }
                }
            val payload = JSONObject()
                .put("count", filtered.size)
                .put("registrations", UnifiedCapabilityBusRegistry.listToJson(filtered))
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("BUS_LIST_FAILED", err.message ?: "Failed to list capability bus")
        }
    }

    private suspend fun handleCall(request: CliBridgeRequest): CliBridgeResponse {
        val registrationId = (request.args["registration_id"] ?: request.args["id"] ?: request.positional.getOrNull(0)).orEmpty().trim()
        val toolName = (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim()
        if (registrationId.isBlank() || toolName.isBlank()) {
            return CliBridgeResponse.error("MISSING_ARGUMENT", "Usage: nexo bus call <registration_id> <tool> [--args <json>]")
        }
        val rawArgs = request.args["args"] ?: request.positional.getOrNull(2) ?: "{}"
        val argsJson = runCatching { JSONObject(rawArgs) }.getOrElse {
            return CliBridgeResponse.error("INVALID_ARGS_JSON", "--args must be a valid JSON object")
        }
        return runCatching {
            val result = callExecutor?.invoke(registrationId, toolName, argsJson, request)
                ?: dispatchOnHostBus(registrationId, toolName, argsJson, request)
            val ok = result.optBoolean("ok", true)
            if (ok) {
                CliBridgeResponse.ok(result.toString())
            } else {
                CliBridgeResponse.error(
                    result.optString("code").ifBlank { "BUS_CALL_FAILED" },
                    result.optString("message").ifBlank { "Capability bus tool call failed" },
                    payloadJson = result.toString(),
                )
            }
        }.getOrElse { err ->
            CliBridgeResponse.error("BUS_CALL_FAILED", err.message ?: "Capability bus call failed")
        }
    }

    private suspend fun loadRegistrations(): List<UnifiedCapabilityRegistration> =
        registrationsProvider?.invoke()
            ?: UnifiedCapabilityBusRegistry.registrationsSuspend(requireNotNull(context) { "Bus context unavailable" })

    private suspend fun dispatchOnHostBus(
        registrationId: String,
        toolName: String,
        argsJson: JSONObject,
        request: CliBridgeRequest,
    ): JSONObject = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Bus context unavailable" }
        val regs = loadRegistrations()
        val reg = regs.firstOrNull {
            it.registrationId.equals(registrationId, ignoreCase = true) ||
                it.metadata["server_id"] == registrationId ||
                it.metadata["connector_id"] == registrationId ||
                it.metadata["preset_id"] == registrationId
        } ?: return@withContext JSONObject()
            .put("ok", false)
            .put("code", "REGISTRATION_NOT_FOUND")
            .put("message", "Capability registration not found: $registrationId")

        val callId = "cli-bus-${UUID.randomUUID().toString().take(12)}"
        when (reg.kind) {
            CapabilityBusKind.MAIL -> {
                val merged = JSONObject(argsJson.toString())
                if (!merged.has("account_id")) reg.metadata["preset_id"]?.let { merged.put("account_id", it) }
                val binding = MailCapabilityBusAdapter.binding(ctx)
                try {
                    val res = binding.executor.execute(AgentToolProtocol.ToolCall(callId, toolName, merged.toString()))
                    JSONObject(res.content)
                } finally {
                    binding.executor.close()
                }
            }

            CapabilityBusKind.CLOUD_DRIVE -> {
                val merged = JSONObject(argsJson.toString())
                if (!merged.has("provider")) reg.metadata["provider"]?.let { merged.put("provider", it) }
                val binding = CloudDriveCapabilityBusAdapter.binding(ctx)
                try {
                    val res = binding.executor.execute(AgentToolProtocol.ToolCall(callId, toolName, merged.toString()))
                    JSONObject(res.content)
                } finally {
                    binding.executor.close()
                }
            }

            CapabilityBusKind.OPENAPI -> {
                val connectorId = reg.metadata["connector_id"].orEmpty()
                val snapshot = ApiConnectorSnapshot.load(ctx)
                val targetTool = snapshot.resolve(toolName)
                    ?: snapshot.tools.firstOrNull {
                        it.connector.id == connectorId &&
                            (it.action.name.equals(toolName, ignoreCase = true) || it.modelName == toolName)
                    }
                    ?: return@withContext JSONObject()
                        .put("ok", false)
                        .put("code", "OPENAPI_TOOL_NOT_FOUND")
                        .put("message", "OpenAPI action not found on ${reg.registrationId}: $toolName")
                val executor = ApiToolExecutor(ctx, snapshot)
                try {
                    val res = executor.execute(AgentToolProtocol.ToolCall(callId, targetTool.modelName, argsJson.toString()))
                    JSONObject(res.content)
                } finally {
                    executor.close()
                }
            }

            CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> {
                val serverId = reg.metadata["server_id"] ?: reg.registrationId.removePrefix("mcp:")
                val result = McpServerManager.callTool(serverId, toolName, argsJson)
                JSONObject().put("ok", true).put("registration_id", reg.registrationId).put("tool", toolName).put("result", result)
            }

            CapabilityBusKind.GENERIC_CONNECTOR -> {
                val connId = reg.metadata["connector_id"] ?: reg.registrationId.removePrefix("connector:")
                ConnectorTool.execute(
                    ctx,
                    JSONObject()
                        .put("connection_id", connId)
                        .put("action", "invoke")
                        .put("capability", toolName)
                        .put("arguments", argsJson),
                )
            }

            CapabilityBusKind.PLUGIN2 -> {
                val pluginId = reg.metadata["plugin_id"] ?: reg.registrationId.removePrefix("plugin2:")
                val out = Plugin2RuntimeManager.get(ctx).invocationBus.invokeAgentOrCli(
                    pluginId = pluginId,
                    handlerOrTool = toolName,
                    args = argsJson,
                    origin = request.origin,
                )
                JSONObject().put("ok", true).put("registration_id", reg.registrationId).put("tool", toolName).put("result", out)
            }
        }
    }
}

internal class McpWithCallCliBridgeHandler(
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
        val argsJson = runCatching { JSONObject(rawArgs) }.getOrElse {
            return CliBridgeResponse.error("INVALID_ARGS_JSON", "--args must be a valid JSON object")
        }
        return runCatching {
            val result = mcpCaller(serverId, toolName, argsJson)
            val payload = JSONObject()
                .put("server_id", serverId)
                .put("tool", toolName)
                .put("result", result)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("MCP_CALL_FAILED", err.message ?: "MCP tool call failed")
        }
    }
}
