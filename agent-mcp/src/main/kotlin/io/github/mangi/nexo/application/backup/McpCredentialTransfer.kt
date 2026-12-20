package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthCredential
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.mcpOAuthHttpsUrl
import io.github.mangi.nexo.agent.mcp.mcpOAuthResource
import io.github.mangi.nexo.agent.mcp.mcpStdioCredentialBinding
import io.github.mangi.nexo.agent.mcp.oauthCredential
import io.github.mangi.nexo.agent.mcp.validateMcpProtectedEndpoint
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpSecretStore
import java.util.UUID
import org.json.JSONObject

/** MCP storage and binding rules for encrypted device transfers. */
class McpCredentialTransfer(
    private val mcpStorage: McpSecretStore,
    private val oauthStore: McpOAuthCredentialStore,
) {
    fun <T> readProtected(server: McpServerSetting, encode: (String, McpCredential) -> T): T? {
        if (!McpAuthorizationType.isBoundCredential(server.authorizationType)) return null
        val endpoint = if (server.authorizationType == McpAuthorizationType.STDIO_ENV) {
            mcpStdioCredentialBinding(server)
        } else {
            validateMcpProtectedEndpoint(server).toString()
        }
        val credential = mcpStorage.protectedCredential(server.id, server.authorizationType, endpoint) ?: return null
        return encode(endpoint, credential)
    }

    fun <T> readOAuth(
        server: McpServerSetting,
        encode: (McpOAuthCredential, String, String) -> T,
    ): T? {
        if (server.authorizationType != McpAuthorizationType.OAUTH) return null
        val resource = mcpOAuthResource(server.url)
        val bindingJson = mcpStorage.oauthBinding(server.id, server.createdAt, resource) ?: return null
        val body = JSONObject(bindingJson)
        val issuer = body.getString("issuer")
        val clientId = body.getString("clientId")
        val redirectUri = body.getString("redirectUri")
        val authorizationEndpoint = body.getString("authorizationEndpoint")
        val tokenEndpoint = body.getString("tokenEndpoint")
        val provider = provider(resource, issuer, clientId, redirectUri, authorizationEndpoint, tokenEndpoint)
        val credential = oauthStore.load(server.id, provider) ?: return null
        // Preserve the exact stored spelling, including an absent trailing slash.
        return encode(credential, authorizationEndpoint, tokenEndpoint)
    }

    fun writeProtected(
        serverId: String,
        endpoint: String,
        authorizationType: String,
        values: Map<String, String>,
        parameterName: String?,
        parameterValue: String?,
    ) {
        val credential = when (authorizationType) {
            McpAuthorizationType.HEADERS -> McpCredential.Headers(values)
            McpAuthorizationType.STDIO_ENV -> McpCredential.StdioEnvironment(values)
            McpAuthorizationType.URL_KEY -> {
                val paramName = parameterName.orEmpty()
                val paramVal = parameterValue.orEmpty()
                if (paramName.isBlank() || paramVal.isBlank()) null
                else McpCredential.UrlKey(paramName, paramVal)
            }
            else -> null
        }
        if (credential != null) {
            mcpStorage.setProtectedCredential(serverId, endpoint, credential)
            mcpStorage.setCredentialGeneration(serverId, UUID.randomUUID().toString())
        }
    }

    fun writeOAuth(
        serverId: String,
        createdAt: Long,
        resource: String,
        issuer: String,
        clientId: String,
        redirectUri: String,
        authorizationEndpoint: String,
        tokenEndpoint: String,
        accessToken: String,
        refreshToken: String?,
        expiresAtMillis: Long?,
        scopes: List<String>,
    ) {
        val provider = provider(resource, issuer, clientId, redirectUri, authorizationEndpoint, tokenEndpoint)
        val credential = oauthCredential(
            binding = provider.binding,
            access = accessToken,
            refresh = refreshToken,
            expires = expiresAtMillis,
            scopes = scopes,
        )
        val bindingJson = JSONObject()
            .put("issuer", issuer)
            .put("clientId", clientId)
            .put("redirectUri", redirectUri)
            .put("authorizationEndpoint", authorizationEndpoint)
            .put("tokenEndpoint", tokenEndpoint)
            .toString()
        mcpStorage.setOAuthBinding(serverId, createdAt, resource, bindingJson)
        oauthStore.save(serverId, provider, credential)
        mcpStorage.setCredentialGeneration(serverId, UUID.randomUUID().toString())
    }

    private fun provider(
        resource: String,
        issuer: String,
        clientId: String,
        redirectUri: String,
        authorizationEndpoint: String,
        tokenEndpoint: String,
    ) = McpOAuthProvider(
        binding = McpOAuthBinding(
            resource = resource,
            issuer = issuer,
            clientId = clientId,
            redirectUri = redirectUri,
            tokenEndpoint = mcpOAuthHttpsUrl(tokenEndpoint),
        ),
        authorizationEndpoint = mcpOAuthHttpsUrl(authorizationEndpoint),
        defaultScopes = emptyList(),
        requiresIssuerInCallback = false,
    )
}
