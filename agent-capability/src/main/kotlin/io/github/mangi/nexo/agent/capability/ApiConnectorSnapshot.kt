package io.github.mangi.nexo.agent.capability

import org.json.JSONArray

class ApiConnectorSnapshot(val tools: List<ApiConnectorRunTool>) {
    private val byModelName = tools.associateBy(ApiConnectorRunTool::modelName)

    fun resolve(modelName: String): ApiConnectorRunTool? = byModelName[modelName]

    fun bindings(service: ApiConnectorService): List<RunHostBinding> = service.bindings(tools)

    fun appendModelTools(destination: JSONArray) = ApiConnectorRunTool.appendModelTools(tools, destination)

    companion object {
        val EMPTY = ApiConnectorSnapshot(emptyList())

        fun load(service: ApiConnectorService) = ApiConnectorSnapshot(service.runTools())

        fun modelToolName(connectorId: String, actionName: String) =
            ApiConnectorRunTool.modelToolName(connectorId, actionName)
    }
}
