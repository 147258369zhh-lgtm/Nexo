package io.github.mangi.nexo.agent.model

import org.json.JSONObject

internal object AgentFileResultFormatter {
    fun balancedCsvSummary(json: JSONObject): Boolean = AgentModelFileResultFormatter.balancedCsvSummary(json)
    fun summarize(toolName: String, json: JSONObject): String? = AgentModelFileResultFormatter.summarize(toolName, json)
}
