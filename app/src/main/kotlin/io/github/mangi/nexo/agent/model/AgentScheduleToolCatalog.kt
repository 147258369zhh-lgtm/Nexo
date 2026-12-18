package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelScheduleToolCatalog

internal object AgentScheduleToolCatalog {
    fun appendTo(tools: JSONArray) = AgentModelScheduleToolCatalog.appendTo(tools)
}
