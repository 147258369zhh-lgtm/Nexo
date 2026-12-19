package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting

class McpConnectionSnapshot(
    val server: McpServerSetting,
    val token: String?,
    val credentialRevision: String?,
    val credential: McpCredential? = null,
    val oauthGrantRevision: String? = null,
)

/** A discovery write must still match the connection and credential revision it observed. */
interface McpConnections {
    suspend fun enabledServers(): List<McpServerSetting>
    suspend fun serverById(id: String): McpServerSetting?
    suspend fun connectionSnapshot(id: String): McpConnectionSnapshot?
    suspend fun oauthConnectionSnapshot(id: String, grant: String): McpConnectionSnapshot?
    suspend fun oauthServerIfGrantCurrent(id: String, grant: String): McpServerSetting?
    suspend fun saveDiscovery(connection: McpConnectionSnapshot, discovered: McpServerSetting): McpServerSetting?
    suspend fun recordDiscoveryFailure(connection: McpConnectionSnapshot, message: String)
}
