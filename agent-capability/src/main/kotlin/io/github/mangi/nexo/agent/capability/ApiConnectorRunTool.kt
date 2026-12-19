package io.github.mangi.nexo.agent.capability

import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class ApiConnectorRunTool(
    val modelName: String,
    val connector: ApiConnectorDefinition,
    val action: ApiConnectorAction,
) {
    companion object {
        fun modelToolName(connectorId: String, actionName: String): String {
            val connectorPart = connectorId.filter(Char::isLetterOrDigit).takeLast(6).ifBlank { "api" }
            val normalized = actionName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(30)
                .ifBlank { "call" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$connectorId\u0000$actionName".toByteArray())
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            return "api_${connectorPart}_${normalized}_$digest"
        }

        fun appendModelTools(tools: List<ApiConnectorRunTool>, destination: JSONArray) {
            tools.forEach { tool ->
                val risk = if (tool.action.destructive) "可能修改外部数据。" else ""
                val description = buildString {
                    append("REST API 连接「").append(tool.connector.name).append("」提供的操作。")
                    if (tool.action.description.isNotBlank()) append(tool.action.description).append('。')
                    append(risk)
                }.take(1_200)
                destination.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", tool.modelName)
                                .put("description", description)
                                .put("parameters", JSONObject(tool.action.inputSchemaJson)),
                        ),
                )
            }
        }
    }
}
