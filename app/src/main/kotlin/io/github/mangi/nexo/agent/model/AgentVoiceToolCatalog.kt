package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelVoiceToolCatalog

/** 将当前已配置的在线或本地语音合成能力暴露为受控 Agent 工具。 */
internal object AgentVoiceToolCatalog {
    const val SYNTHESIZE = AgentModelVoiceToolCatalog.SYNTHESIZE
    val names: Set<String> = AgentModelVoiceToolCatalog.names

    fun appendTo(tools: JSONArray) = AgentModelVoiceToolCatalog.appendTo(tools)
}
