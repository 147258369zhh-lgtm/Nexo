package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelMemoryToolCatalog

internal object AgentMemoryToolCatalog {
    fun appendTo(tools: JSONArray, writable: Boolean = true) =
        AgentModelMemoryToolCatalog.appendTo(tools, writable)
}
