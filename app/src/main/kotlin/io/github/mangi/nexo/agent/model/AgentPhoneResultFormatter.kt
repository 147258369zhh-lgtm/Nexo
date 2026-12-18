package io.github.mangi.nexo.agent.model

import org.json.JSONObject

internal object AgentPhoneResultFormatter {
    fun summarize(toolName: String, json: JSONObject): String? = AgentModelPhoneResultFormatter.summarize(toolName, json)
}
