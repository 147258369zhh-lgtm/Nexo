package io.github.mangi.nexo.agent.control

import org.json.JSONArray
import org.json.JSONObject

object ApiConnectorStateControlProvider : NexoControlProvider {
    override val providerId = "api_connector_state"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.api_connectors",
            title = "REST API 连接",
            category = "智能",
            summary = "读取 API 连接和已发现操作的启用状态，不返回地址、认证配置或凭据",
        ) { context ->
            val connectors = io.github.mangi.nexo.agent.capability.ApiConnectorStore(context).load()
            JSONObject().put("connectors", JSONArray(connectors.map { connector ->
                JSONObject().put("id", connector.id).put("name", connector.name)
                    .put("enabled", connector.enabled)
                    .put("binding", ApiConnectorSettingsControlProvider.snapshot(connector).getString("binding"))
                    .put("actions", JSONArray(connector.actions.map { action ->
                        JSONObject().put("name", action.name).put("method", action.method)
                            .put("enabled", action.enabled).put("destructive", action.destructive)
                            .put("binding", ApiConnectorSettingsControlProvider.snapshot(connector, action.name).getString("binding"))
                    }))
            }))
        }
    }
}
