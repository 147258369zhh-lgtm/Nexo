package io.github.mangi.nexo.agent.connector

import org.json.JSONObject

class ConnectorToolCatalog(
    private val function: (String, String, JSONObject) -> JSONObject,
) {
    fun appendTo(tools: org.json.JSONArray) {
        tools.put(
            function(
                "connector_call",
                "Connect to and call Nexo Connector SDK transports: REST, WebSocket, JSON-RPC, GraphQL, SSE, Unix Socket, " +
                    "Shell/STDIO, Android Broadcast, MediaStore, read-only SQLite, Intent/Deep Link, SAF and ContentProvider. " +
                    "Connection setup is performed where required; action=probe explicitly tests health. Risky operations require local user confirmation; model arguments cannot approve them.",
                JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("protocol", JSONObject().put("type", "string"))
                            .put("connection_id", JSONObject().put("type", "string"))
                            .put("endpoint", JSONObject().put("type", "string"))
                            .put("token", JSONObject().put("type", "string"))
                            .put("socket_path", JSONObject().put("type", "string"))
                            .put("capability", JSONObject().put("type", "string"))
                            .put("action", JSONObject().put("type", "string").put("enum", org.json.JSONArray(listOf("probe", "invoke"))))
                            .put("arguments", JSONObject().put("type", "object")),
                    )
                    .put("required", org.json.JSONArray().put("action")),
            ),
        )
    }
}
