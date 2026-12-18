package io.github.mangi.nexo.agent.model

import org.json.JSONObject
import io.github.mangi.nexo.agent.model.AgentModelConversationToolCatalog

/** 只声明当前会话的历史检索，不允许模型指定其他会话身份。 */
internal object AgentConversationToolCatalog {
    const val READ_HISTORY = AgentModelConversationToolCatalog.READ_HISTORY

    fun schema(): JSONObject = AgentModelConversationToolCatalog.schema()
}
