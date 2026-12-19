package io.github.mangi.nexo.agent.capability

object CapabilitySecretAliases {
    const val PREFIX_MCP = "mcp:"
    const val PREFIX_OAUTH = "oauth:"
    const val PREFIX_OPENAPI = "openapi:"
    const val PREFIX_CONNECTOR = "connector:"
    fun mcpAlias(serverId: String): String = "$PREFIX_MCP$serverId"
    fun oauthAlias(serverId: String): String = "$PREFIX_OAUTH$serverId"
    fun openApiAlias(connectorId: String): String = "$PREFIX_OPENAPI$connectorId"
    fun connectorAlias(connectorId: String): String = "$PREFIX_CONNECTOR$connectorId"
}
