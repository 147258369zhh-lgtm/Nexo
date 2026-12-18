package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelProjectToolCatalog

internal object AgentProjectToolCatalog {
    val names: Set<String> = AgentModelProjectToolCatalog.names

    fun appendTo(tools: JSONArray) = AgentModelProjectToolCatalog.appendTo(tools)
}
