package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import okhttp3.OkHttpClient

internal fun ApiConnectorService(
    context: Context,
    baseClient: OkHttpClient = AgentHttpClient.client,
    connectorStore: ApiConnectorStore? = null,
    secretStore: McpSecretStore = McpSecretStore(context),
    allowPrivateEndpoints: Boolean = false,
    vaultRepository: CredentialVaultRepository = CredentialVaultRepository(context),
): ApiConnectorService = ApiConnectorService(
    context, baseClient, connectorStore, secretStore, allowPrivateEndpoints, vaultRepository,
    RuntimeInvocationScope::isEgressRecipientCurrent,
)

internal fun ApiOAuth2Client(context: Context): ApiOAuth2Client =
    ApiOAuth2Client(context, secretStore = McpSecretStore(context))

internal fun ApiToolExecutor(
    context: Context,
    snapshot: ApiConnectorSnapshot,
    baseClient: OkHttpClient = AgentHttpClient.client,
    oauthAccessTokenProvider: ((ApiConnectorDefinition, Boolean) -> String)? = null,
    secretStore: McpSecretStore = McpSecretStore(context),
    allowPrivateEndpoints: Boolean = false,
): ApiToolExecutor = ApiToolExecutor(
    context, snapshot.tools, baseClient, oauthAccessTokenProvider, secretStore, allowPrivateEndpoints,
    CredentialVaultRepository(context), RuntimeInvocationScope::isEgressRecipientCurrent,
)
