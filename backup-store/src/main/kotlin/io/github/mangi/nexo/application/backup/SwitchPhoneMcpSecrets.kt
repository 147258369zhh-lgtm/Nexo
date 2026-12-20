package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.core.safeLogType

/** Read individual MCP slots independently so one unavailable credential does not hide others. */
suspend fun <Server> PortableSecretsBundle.withMcpSecrets(
    layout: SwitchPhoneLayout,
    servers: suspend () -> List<Server>,
    id: (Server) -> String,
    bearer: (String) -> String?,
    readProtected: (Server) -> PortableMcpProtectedCredential?,
    readOAuth: (Server) -> PortableMcpOAuthCredential?,
    preferenceKeys: () -> Set<String>,
    logger: AgentLogger,
): PortableSecretsBundle {
    val mcpBearerTokens = linkedMapOf<String, String>()
    val mcpProtectedCredentials = linkedMapOf<String, PortableMcpProtectedCredential>()
    val mcpOAuthCredentials = linkedMapOf<String, PortableMcpOAuthCredential>()
    val mcpOAuthCustodianSecrets = linkedMapOf<String, String>()
    captureOptional { servers() }.getOrDefault(emptyList()).forEach { server ->
        val serverId = id(server)
        captureOptional { bearer(serverId) }
            .getOrNull()
            ?.takeIf(String::isNotBlank)
            ?.let { mcpBearerTokens[serverId] = it }
        captureOptional { readProtected(server) }
            .onFailure { logger.warn("Skipped unreadable MCP protected credential: ${it.safeLogType()}") }
            .getOrNull()
            ?.let { mcpProtectedCredentials[serverId] = it }
        captureOptional { readOAuth(server) }
            .onFailure { logger.warn("Skipped unreadable MCP OAuth credential: ${it.safeLogType()}") }
            .getOrNull()
            ?.let { mcpOAuthCredentials[serverId] = it }
    }
    preferenceKeys().sorted().forEach { prefKey ->
        if (!prefKey.startsWith(layout.BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)) return@forEach
        val serverId = prefKey.removePrefix(layout.BEARER_OAUTH_CUSTODIAN_PREF_PREFIX)
        if (serverId.isBlank()) return@forEach
        captureOptional { bearer(layout.OAUTH_CUSTODIAN_KEY_PREFIX + serverId) }
            .getOrNull()
            ?.takeIf(String::isNotBlank)
            ?.let { mcpOAuthCustodianSecrets[serverId] = it }
    }
    return copy(
        mcpBearerTokens = mcpBearerTokens,
        mcpProtectedCredentials = mcpProtectedCredentials,
        mcpOAuthCredentials = mcpOAuthCredentials,
        mcpOAuthCustodianSecrets = mcpOAuthCustodianSecrets,
    )
}

fun PortableSecretsBundle.restoreMcpOAuth(
    layout: SwitchPhoneLayout,
    writeOAuth: (String, PortableMcpOAuthCredential) -> Unit,
    writeBearer: (String, String) -> Unit,
) {
    mcpOAuthCredentials.forEach { (id, entry) -> writeOAuth(id, entry) }
    mcpOAuthCustodianSecrets.forEach { (serverId, secret) ->
        if (serverId.isNotBlank() && secret.isNotBlank()) {
            writeBearer(layout.OAUTH_CUSTODIAN_KEY_PREFIX + serverId, secret)
        }
    }
}
