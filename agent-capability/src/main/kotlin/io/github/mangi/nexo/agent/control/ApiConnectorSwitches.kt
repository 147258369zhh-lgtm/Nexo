package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.capability.ApiConnectorDefinition

interface ApiConnectorSwitches {
    fun connectors(): List<ApiConnectorDefinition>
    fun setEnabled(connectorId: String, enabled: Boolean): List<ApiConnectorDefinition>
    fun setActionEnabled(connectorId: String, actionName: String, enabled: Boolean): List<ApiConnectorDefinition>
}
