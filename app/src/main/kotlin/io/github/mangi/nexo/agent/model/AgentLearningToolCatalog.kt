package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelLearningToolCatalog

internal object AgentLearningToolCatalog {
    fun appendTo(tools: JSONArray) = AgentModelLearningToolCatalog.appendTo(tools)
}
