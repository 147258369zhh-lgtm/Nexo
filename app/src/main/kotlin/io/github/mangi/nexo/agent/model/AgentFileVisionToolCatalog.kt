package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelFileVisionToolCatalog

/** 文件路径到模型视觉输入的通用能力，不依赖任何个人数据 Provider。 */
internal object AgentFileVisionToolCatalog {
    fun appendTo(tools: JSONArray) = AgentModelFileVisionToolCatalog.appendTo(tools)
}
