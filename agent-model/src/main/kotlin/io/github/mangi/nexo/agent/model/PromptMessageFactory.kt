package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object PromptMessageFactory {
    internal const val REQUIRED_TOOLS = "_nexo_prompt_required_tools"
    internal const val ANY_TOOLS = "_nexo_prompt_any_tools"

    fun system(content: String, vararg requires: String): JSONObject =
        JSONObject().put("role", "system").put("content", content).also {
            if (requires.isNotEmpty()) it.put(REQUIRED_TOOLS, JSONArray(requires.toList()))
        }

    fun systemAny(content: String, vararg anyOf: String): JSONObject =
        JSONObject().put("role", "system").put("content", content).also {
            if (anyOf.isNotEmpty()) it.put(ANY_TOOLS, JSONArray(anyOf.toList()))
        }

    fun developer(content: String): JSONObject = JSONObject().put("role", "developer").put("content", content)
}
