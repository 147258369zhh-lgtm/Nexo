package io.github.mangi.nexo.agent.capability

object ApiConnectorAuthType {
    const val NONE = "none"
    const val BEARER = "bearer"
    const val HEADER = "header"
    const val OAUTH2 = "oauth2"
    const val WEB_SESSION = "web_session"
    const val VAULT_CREDENTIAL = "vault_credential"

    val values = setOf(NONE, BEARER, HEADER, OAUTH2, WEB_SESSION, VAULT_CREDENTIAL)

    fun isVaultBacked(authType: String): Boolean =
        authType == WEB_SESSION || authType == VAULT_CREDENTIAL
}

data class ApiOAuth2Configuration(
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val clientId: String,
    val scopes: List<String> = emptyList(),
    val usesClientSecret: Boolean = false,
) {
    companion object {
        const val REDIRECT_URI = "nexo://capability-oauth/callback"
    }
}

fun apiConnectorSecretKey(connectorId: String): String = "api_$connectorId"

object ApiHttpMethod {
    const val GET = "GET"
    const val POST = "POST"
    const val PUT = "PUT"
    const val PATCH = "PATCH"
    const val DELETE = "DELETE"

    val values = setOf(GET, POST, PUT, PATCH, DELETE)
}

data class ApiConnectorAction(
    val name: String,
    val description: String,
    val method: String,
    val path: String,
    val inputSchemaJson: String,
    val pathParameters: List<String> = emptyList(),
    val queryParameters: List<String> = emptyList(),
    val headerParameters: List<String> = emptyList(),
    val bodyParameters: List<String> = emptyList(),
    val requestBodyRequired: Boolean = false,
    val enabled: Boolean = false,
    val destructive: Boolean = true,
    val contentType: String = "application/json",
) {
    val isReadOnly: Boolean get() = method == ApiHttpMethod.GET && !destructive
}

data class ApiConnectorDefinition(
    val id: String,
    val name: String,
    val description: String = "",
    val baseUrl: String,
    val enabled: Boolean = true,
    val authType: String = ApiConnectorAuthType.NONE,
    val authHeaderName: String = "X-API-Key",
    val oauth: ApiOAuth2Configuration? = null,
    val actions: List<ApiConnectorAction> = emptyList(),
    val sourceUrl: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val vaultEntryId: String? = null,
    val allowPrivateEndpoints: Boolean = false,
) {
    val activeActions: List<ApiConnectorAction>
        get() = if (enabled) actions.filter(ApiConnectorAction::enabled) else emptyList()
}

data class ApiConnectorImportResult(
    val connector: ApiConnectorDefinition,
    val skippedOperations: Int,
)
