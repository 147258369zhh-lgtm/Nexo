package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.mangi.nexo.data.repository.CredentialVaultRepository

internal suspend fun createNetworkConnector(
    protocol: String,
    endpoint: String,
    bearerToken: String?,
    security: ConnectorSecurityManager,
    vault: CredentialVaultRepository,
    vaultEntryId: String?,
): ConnectorTransport {
    val id = vaultEntryId?.trim()?.takeIf(String::isNotEmpty)
    val revision = if (id == null) null else withContext(Dispatchers.IO) {
        check(vault.matchesUrl(id, endpoint)) { "VAULT_CREDENTIAL_MISSING" }
        checkNotNull(vault.revision(id)) { "VAULT_CREDENTIAL_MISSING" }
    }
    return networkConnectorTransport(protocol, endpoint, bearerToken, security, AgentHttpClient.client, id != null) {
        try {
            vault.resolveRequestHeadersForUrl(endpoint, id, revision)
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
            if (id != null) error("VAULT_CREDENTIAL_MISSING")
            AndroidAgentLogger.warnThrottled("connector_optional_vault_unavailable") { "Optional connector credentials unavailable" }
            emptyMap()
        }
    }
}

internal suspend fun createSavedConnector(
    context: Context,
    config: SavedConnectorConfig,
    bearerToken: String?,
    security: ConnectorSecurityManager,
): ConnectorTransport {
    return ConfiguredConnectorTransport(config, ConnectorConfigStore(context), when (config.protocol) {
        in SavedConnectorConfig.NETWORK_PROTOCOLS -> createNetworkConnector(
            config.protocol, config.endpoint, bearerToken, security, CredentialVaultRepository(context), config.vaultEntryId,
        )
        "unix_socket" -> UnixSocketConnectorTransport(config.socketPath, security)
        "broadcast" -> BroadcastConnectorTransport(context, security)
        "mediastore" -> MediaStoreConnectorTransport(context, security)
        "sqlite" -> SqliteConnectorTransport(context.applicationContext.getDatabasePath(DatabaseRegistry.CORE_DB_NAME), security)
        "shell", "stdio" -> ShellConnectorTransport(context, security)
        "intent" -> AndroidLocalConnectorTransport(context, security)
        else -> error("不支持的连接协议：${config.protocol}")
    })
}
