package io.github.mangi.nexo.agent.capability

import org.json.JSONArray
import org.json.JSONObject

object NexoToolDiscoveryCatalog {
    const val SEARCH = "tool_search"
    const val DESCRIBE = "tool_describe"
    const val ACTIVATE = "tool_activate"
    val NAMES = setOf(SEARCH, DESCRIBE, ACTIVATE)

    fun schemas(): JSONArray = JSONArray()
        .put(function(
            name = SEARCH,
            description = "Search Nexo capabilities without loading their full schemas. Use short task keywords (e.g. image, video, music, cloud_media, subagent, linux, ubuntu, terminal, browser, plugin, miniapp, nexo_control, mail, drive, automation, files, screen, calendar). This does not execute or activate a tool.",
            properties = JSONObject()
                .put("query", string("Task keywords, for example: image, video, music, subagent, linux, browser, plugin, miniapp, mail, drive, automation, files, screen, calendar, terminal", minLength = 1))
                .put("limit", integer("Maximum results", 1, 20, default = 8)),
            required = arrayOf("query"),
        ))
        .put(function(
            name = DESCRIBE,
            description = "Read capability metadata, required device capabilities, effect class and replay policy. This does not execute the tool.",
            properties = JSONObject().put("tool_id", string("Exact tool id returned by tool_search")),
            required = arrayOf("tool_id"),
        ))
        .put(function(
            name = ACTIVATE,
            description = "Activate one discovered tool for this run. Its full JSON schema becomes available on the next model round. Activation never grants permissions. At the active schema limit, replace an unused active tool with replace_tool_id.",
            properties = JSONObject().put("tool_id", string("Exact available tool id"))
                .put("replace_tool_id", string("Optional currently active tool id to remove from the next model request; does not cancel work or revoke execution permissions")),
            required = arrayOf("tool_id"),
        ))

    private fun function(
        name: String,
        description: String,
        properties: JSONObject,
        required: Array<String>,
    ): JSONObject = JSONObject()
        .put("type", "function")
        .put("function", JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(required.toList()))
                .put("additionalProperties", false)))

    private fun string(description: String, minLength: Int = 1): JSONObject = JSONObject()
        .put("type", "string")
        .put("description", description)
        .put("minLength", minLength)

    private fun integer(description: String, minimum: Int, maximum: Int, default: Int): JSONObject = JSONObject()
        .put("type", "integer")
        .put("description", description)
        .put("minimum", minimum)
        .put("maximum", maximum)
        .put("default", default)
}
