package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelWebToolCatalog

/** 公开网页搜索与静态正文读取不改变共享浏览器会话。 */
internal object AgentWebToolCatalog {
    fun appendTo(tools: JSONArray, includeSearch: Boolean = true) =
        AgentModelWebToolCatalog.appendTo(tools, includeSearch)
}
