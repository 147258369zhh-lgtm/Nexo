package io.github.mangi.nexo.agent.connector

import io.github.zhh_lgtm.nexo.run.RunCancellationHandle
import org.json.JSONObject

class ConnectorTool<C : RunCancellationHandle>(
    private val requests: ConnectorTransports.Request,
    private val currentController: () -> C?,
    private val currentTool: () -> String?,
    private val authorize: suspend (C?, String, String, JSONObject) -> Boolean,
) {
    suspend fun execute(raw: JSONObject): JSONObject {
        val (protocol, transport) = requests.open(raw)
        return transport.use { active ->
            val controller = currentController()
            val cancellation = controller?.registerCancel(active::close)
            try {
                controller?.throwIfCancelled()
                if (raw.optString("action") == "probe" || protocol !in setOf("jsonrpc", "graphql")) {
                    val probe = active.probe()
                    controller?.throwIfCancelled()
                    require(probe.available) { probe.detail }
                    if (raw.optString("action") == "probe") {
                        return@use JSONObject()
                            .put("ok", true)
                            .put("protocol", protocol)
                            .put("detail", probe.detail)
                            .put("checkedAt", probe.checkedAt)
                    }
                }
                val capabilityId = mapCapability(protocol, raw.optString("capability"))
                // Skip duplicate PolicyEngine prompt when already authorized by NexoExecutionGate for this call.
                val gateAuthorized = currentTool() == "connector_call"
                val approved = gateAuthorized || authorize(controller, protocol, capabilityId, raw)
                require(approved) { "用户未批准连接操作" }
                val arguments = raw.optJSONObject("arguments") ?: JSONObject().also { args ->
                    raw.keys().forEach { key ->
                        if (key !in CONNECTOR_FIELDS) args.put(key, raw.opt(key))
                    }
                }
                if (requiresConfirmation(protocol, capabilityId)) arguments.put("confirmed", true)
                val request = ConnectorInvocation(
                    capabilityId = capabilityId,
                    arguments = arguments,
                )
                val result = active.invoke(request)
                controller?.throwIfCancelled()
                resultEnvelope(protocol, result)
            } finally {
                cancellation?.close()
            }
        }
    }

    private fun mapCapability(protocol: String, requested: String): String {
        if (requested.isNotBlank()) return requested
        return when (protocol) {
            "rest" -> "request"
            "websocket", "unix_socket", "broadcast" -> "send"
            "jsonrpc" -> "call"
            "graphql" -> "query"
            "sse" -> "listen"
            "shell", "stdio" -> "exec"
            "mediastore" -> "query"
            "sqlite" -> "query"
            "package" -> "package_info"
            "content_provider" -> "query_uri"
            "saf" -> "read_uri"
            "intent", "deep_link" -> "open_uri"
            else -> requested
        }
    }

    private fun requiresConfirmation(protocol: String, capability: String): Boolean =
        protocol in setOf("rest", "websocket", "jsonrpc", "graphql", "unix_socket", "shell", "stdio", "broadcast", "intent", "deep_link") &&
            capability !in setOf("package_info", "query_uri", "read_uri")

    private val CONNECTOR_FIELDS = setOf(
        "protocol", "endpoint", "token", "socket_path", "capability", "action", "arguments",
        "connection_id", "vault_entry_id",
    )

    companion object {
        fun resultEnvelope(protocol: String, result: ConnectorResult): JSONObject = JSONObject()
            .put("ok", result.success)
            .put("protocol", protocol)
            .put("result", result.json)
            .apply {
                if (!result.success) {
                    put("code", result.errorCode ?: "CONNECTOR_REMOTE_ERROR")
                    result.errorMessage?.let { put("message", it.take(1000)) }
                }
                result.text?.let { put("text", it.take(256_000)) }
            }
    }
}
