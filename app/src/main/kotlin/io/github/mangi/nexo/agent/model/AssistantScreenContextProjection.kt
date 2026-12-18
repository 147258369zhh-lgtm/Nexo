package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

internal object AssistantScreenContextProjection {
    const val MAX_CHARS = AgentModelAssistantScreenContextProjection.MAX_CHARS

    fun bound(text: String): String = AgentModelAssistantScreenContextProjection.bound(text)
    fun attach(message: JSONObject, context: String) = AgentModelAssistantScreenContextProjection.attach(message, context)
    fun project(messages: JSONArray): JSONArray = AgentModelAssistantScreenContextProjection.project(messages)
}
