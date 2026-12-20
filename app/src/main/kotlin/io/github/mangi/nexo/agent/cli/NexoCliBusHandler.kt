package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.capability.appCapabilityBus
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.ApiToolExecutor
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.connectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class CliBusHost(private val ctx: Context) {
    fun handler() = BusCliBridgeHandler(
        registrationsProvider = ::loadRegistrations,
        encodeList = UnifiedCapabilityBusRegistry.Companion::listToJson,
        callExecutor = ::dispatchOnHostBus,
    )

    private suspend fun loadRegistrations() = appCapabilityBus(ctx).registrationsSuspend()

    private suspend fun dispatchOnHostBus(
        registrationId: String,
        toolName: String,
        argsJson: JSONObject,
        request: CliBridgeRequest,
    ): JSONObject = withContext(Dispatchers.IO) {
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
                val binding = MailCapabilityBusAdapter.binding(ctx, appSecretCustodian(ctx), RuntimeInvocationScope::isEgressRecipientCurrent)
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
                val binding = CloudDriveCapabilityBusAdapter.binding(appSecretCustodian(ctx), RuntimeInvocationScope::isEgressRecipientCurrent)
                try {
                    val res = binding.executor.execute(AgentToolProtocol.ToolCall(callId, toolName, merged.toString()))
                    JSONObject(res.content)
                } finally {
                    binding.executor.close()
                }
            }

            CapabilityBusKind.OPENAPI -> {
                val connectorId = reg.metadata["connector_id"].orEmpty()
                val snapshot = ApiConnectorSnapshot.load(ApiConnectorService(ctx))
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
                connectorTool(ctx).execute(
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
