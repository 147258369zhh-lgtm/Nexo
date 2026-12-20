package io.github.mangi.nexo.agent.connector

import android.content.Context
import java.io.File
import org.json.JSONObject

class ConnectorTransports(
    private val context: Context,
    private val store: () -> ConnectorConfigStore,
    private val database: () -> File,
    private val network: () -> ConnectorNetwork,
) {
    fun interface Request {
        suspend fun open(raw: JSONObject): Pair<String, ConnectorTransport>
    }

    fun requests(configs: ConnectorConfigStore): Request = Request { raw ->
        val savedId = raw.optString("connection_id").takeIf(String::isNotBlank)
        if (savedId != null) {
            val config = configs.load().firstOrNull { it.id == savedId && it.enabled }
                ?: error("连接配置不存在或已停用：$savedId")
            config.protocol.lowercase() to saved(config, configs.tokenOrThrow(config), ConnectorSecurityManager())
        } else {
            val protocol = raw.optString("protocol").lowercase()
            protocol to temporary(protocol, raw, ConnectorSecurityManager())
        }
    }

    private suspend fun temporary(
        protocol: String,
        raw: JSONObject,
        security: ConnectorSecurityManager,
    ): ConnectorTransport = if (protocol in SavedConnectorConfig.NETWORK_PROTOCOLS) {
        network().open(
            protocol, required(raw, "endpoint"),
            if (protocol == "rest") null else raw.optString("token").takeIf(String::isNotBlank),
            security, if (raw.isNull("vault_entry_id")) null else raw.getString("vault_entry_id"),
        )
    } else {
        local(protocol, security) { required(raw, "socket_path") }
    }

    suspend fun saved(
        config: SavedConnectorConfig,
        bearerToken: String?,
        security: ConnectorSecurityManager,
    ): ConnectorTransport {
        val current = store()
        val transport = when (config.protocol) {
            in SavedConnectorConfig.NETWORK_PROTOCOLS -> network().open(
                config.protocol, config.endpoint, bearerToken, security, config.vaultEntryId,
            )
            in SavedConnectorConfig.SUPPORTED_PROTOCOLS -> local(config.protocol, security) { config.socketPath }
            else -> error("不支持的连接协议：${config.protocol}")
        }
        return ConfiguredConnectorTransport(config, current, transport)
    }

    private fun local(
        protocol: String,
        security: ConnectorSecurityManager,
        socket: () -> String,
    ): ConnectorTransport = when (protocol) {
        "unix_socket" -> UnixSocketConnectorTransport(socket(), security)
        "shell", "stdio" -> ShellConnectorTransport(context, security)
        "broadcast" -> BroadcastConnectorTransport(context, security)
        "mediastore" -> MediaStoreConnectorTransport(context, security)
        "sqlite" -> SqliteConnectorTransport(database(), security)
        "intent", "deep_link", "content_provider", "saf", "package" -> AndroidLocalConnectorTransport(context, security)
        else -> throw IllegalArgumentException("不支持的连接协议：$protocol")
    }

    private fun required(raw: JSONObject, name: String): String =
        raw.optString(name).trim().takeIf(String::isNotBlank) ?: error("缺少参数：$name")
}
