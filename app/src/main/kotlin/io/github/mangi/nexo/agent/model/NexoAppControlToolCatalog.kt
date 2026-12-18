package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelNexoAppControlToolCatalog

internal object NexoAppControlToolCatalog {
    fun appendTo(tools: JSONArray) = AgentModelNexoAppControlToolCatalog.appendTo(tools)
}
