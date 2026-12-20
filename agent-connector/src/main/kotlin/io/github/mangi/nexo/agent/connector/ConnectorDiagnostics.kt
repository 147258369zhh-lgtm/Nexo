package io.github.mangi.nexo.agent.connector

import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class ConnectorServiceAuthState { CONNECTED, NEEDS_REAUTH, DISCONNECTED }

data class ConnectorBaseServiceStatus(
    val state: ConnectorServiceAuthState,
    val detail: String? = null,
    val readFailed: Boolean = false,
)

internal fun resolveCloudDriveAuthState(
    rawJson: String?,
    is115: Boolean,
    nowEpochMs: Long = System.currentTimeMillis(),
): ConnectorServiceAuthState {
    if (rawJson.isNullOrBlank()) return ConnectorServiceAuthState.DISCONNECTED
    return runCatching {
        val json = JSONObject(rawJson)
        val token = json.optString("token")
        if (token.isBlank()) return ConnectorServiceAuthState.NEEDS_REAUTH
        val expiresMs = json.optLong("expires", 0L)
        val refresh = if (is115) (json.opt("refresh") as? String)?.takeIf(String::isHeaderToken) else null
        if (Instant.ofEpochMilli(expiresMs).isAfter(Instant.ofEpochMilli(nowEpochMs)) || refresh != null) {
            ConnectorServiceAuthState.CONNECTED
        } else {
            ConnectorServiceAuthState.NEEDS_REAUTH
        }
    }.getOrDefault(ConnectorServiceAuthState.NEEDS_REAUTH)
}

internal fun resolveMailAuthState(
    presetId: String,
    account: MailAccountStatus?,
    readFailed: Boolean = false,
): ConnectorBaseServiceStatus = when {
    readFailed -> ConnectorBaseServiceStatus(ConnectorServiceAuthState.NEEDS_REAUTH, readFailed = true)
    account == null -> ConnectorBaseServiceStatus(ConnectorServiceAuthState.DISCONNECTED)
    presetId == "outlook_mail" && account.outlookClientId.isNullOrBlank() ->
        ConnectorBaseServiceStatus(ConnectorServiceAuthState.NEEDS_REAUTH, account.email)
    else -> ConnectorBaseServiceStatus(ConnectorServiceAuthState.CONNECTED, account.email)
}

class ConnectorDiagnostics(
    private val secrets: () -> AliasCredentialStore,
    private val registry: () -> ConnectorRegistry,
    private val transports: ConnectorTransports,
) {
    suspend fun baseServices(): Map<String, ConnectorBaseServiceStatus> =
        withContext(Dispatchers.IO) {
            val secrets = secrets()
            val mailConnection = MailConnection(secrets)
            val now = System.currentTimeMillis()
            buildMap {
                listOf("pan115" to CloudDriveProvider.DRIVE_115, "pan123" to CloudDriveProvider.DRIVE_123).forEach { (id, provider) ->
                    val status = runCatching {
                        val raw = ConnectorCredentialAliases.drive(provider).load(secrets)
                        ConnectorBaseServiceStatus(resolveCloudDriveAuthState(raw, is115 = id == "pan115", nowEpochMs = now))
                    }.getOrElse {
                        ConnectorBaseServiceStatus(ConnectorServiceAuthState.NEEDS_REAUTH)
                    }
                    put(id, status)
                }
                MailDirectory.providers.forEach { preset ->
                    val status = try {
                        resolveMailAuthState(preset.id, mailConnection.account(preset))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        resolveMailAuthState(preset.id, null, readFailed = true)
                    }
                    put(preset.id, status)
                }
            }
        }

    suspend fun probeSaved(config: SavedConnectorConfig, store: ConnectorConfigStore): ConnectorHealth =
        withContext(Dispatchers.IO) {
            registry().use { registry ->
                transports.saved(config, store.tokenOrThrow(config), registry.security()).use { it.probe() }
            }
        }

    suspend fun probeWebSocket(endpoint: String): ConnectorHealth =
        withContext(Dispatchers.IO) {
            registry().use { registry ->
                URI(endpoint).host?.let(registry.security()::allowHost)
                registry.webSocket(endpoint).probe()
            }
        }
}
