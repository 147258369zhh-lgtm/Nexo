package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelTerminalToolCatalog

internal object AgentTerminalToolCatalog {
    val names: Set<String> = AgentModelTerminalToolCatalog.names

    fun missingActionParameter(toolName: String, arguments: JSONObject): String? =
        AgentModelTerminalToolCatalog.missingActionParameter(toolName, arguments)

    fun appendTo(tools: JSONArray) = AgentModelTerminalToolCatalog.appendTo(tools)
}
