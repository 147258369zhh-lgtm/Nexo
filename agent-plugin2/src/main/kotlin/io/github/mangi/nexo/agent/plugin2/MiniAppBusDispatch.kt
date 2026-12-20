package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject

/** Dispatch only after MiniAppBrokerExtensions resolves and authorizes the registration. */
class MiniAppBusDispatch(
    private val mcp: suspend (String, String, JSONObject) -> JSONObject,
    private val connector: suspend (JSONObject) -> JSONObject,
    private val executeBound: suspend (CapabilityBusKind, String, JSONObject) -> String,
) : MiniAppBusToolExecutor {
    override suspend fun execute(
        registration: UnifiedCapabilityRegistration,
        toolId: String,
        args: JSONObject,
    ): JSONObject = when (registration.kind) {
        CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> {
            val serverId = registration.metadata["server_id"]?.takeIf(String::isNotBlank)
                ?: registration.registrationId.removePrefix("mcp:")
            mcp(serverId, toolId, args)
        }
        CapabilityBusKind.OPENAPI, CapabilityBusKind.MAIL, CapabilityBusKind.CLOUD_DRIVE -> {
            val effective = when (registration.kind) {
                CapabilityBusKind.MAIL -> args.withDefault("account_id", registration.metadata["preset_id"])
                CapabilityBusKind.CLOUD_DRIVE -> args.withDefault("provider", registration.metadata["provider"])
                else -> args
            }
            val content = executeBound(registration.kind, toolId, effective)
            runCatching { JSONObject(content) }.getOrElse { JSONObject().put("text", content) }
        }
        CapabilityBusKind.GENERIC_CONNECTOR -> {
            val connId = registration.metadata["connector_id"]?.takeIf(String::isNotBlank)
                ?: registration.registrationId.removePrefix("connector:")
            connector(
                JSONObject()
                    .put("connection_id", connId)
                    .put("action", "invoke")
                    .put("capability", toolId)
                    .put("arguments", args),
            )
        }
        else -> throw Plugin2InvocationDenied(
            "暂不支持插件直接调用该能力类型：${registration.kind.wireValue}",
            "PLUGIN2_BUS_KIND_UNSUPPORTED",
        )
    }

    private fun JSONObject.withDefault(key: String, value: String?) = JSONObject(toString()).apply {
        if (!has(key) && value != null) put(key, value)
    }
}
