package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpConnectionSnapshot
import io.github.mangi.nexo.data.repository.McpConnections
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

class McpServerOperations(
    private val connections: McpConnections,
    private val clients: McpClientFactory,
) {
    suspend fun isAvailable(frozen: McpRunTool): Boolean = withContext(Dispatchers.IO) {
        try {
            val grant = frozen.oauthGrantRevision
            if (grant != null) {
                val current = connections.oauthServerIfGrantCurrent(frozen.server.id, grant)
                return@withContext current?.let(frozen::matchesServer) == true
            }
            val connection = connections.connectionSnapshot(frozen.server.id)
            connection != null && frozen.matchesServer(connection.server) &&
                connection.token == frozen.bearerToken && connection.credentialRevision == frozen.credentialRevision
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is RunStopSignal) throw failure
            false
        }
    }

    suspend fun refreshGrant(tool: McpRunTool, grant: String): McpConnectionSnapshot? =
        connections.oauthConnectionSnapshot(tool.server.id, grant)?.takeIf {
            it.oauthGrantRevision == grant && tool.matchesServer(it.server)
        }

    suspend fun discover(
        server: McpServerSetting,
        bearerToken: String?,
    ): McpServerSetting = discoverWithAuthentication(server, bearerToken, null)

    suspend fun discoverWithCredential(server: McpServerSetting, credential: McpCredential): McpServerSetting =
        discoverWithAuthentication(server, null, credential)

    suspend fun discover(connection: McpConnectionSnapshot): McpServerSetting =
        discoverWithAuthentication(connection.server, connection.token, connection.credential)

    private suspend fun discoverWithAuthentication(server: McpServerSetting, bearerToken: String?, credential: McpCredential?): McpServerSetting =
        withClient(server, bearerToken, credential = credential) { client ->
            val discovery = client.discoverTools()
            val availableNames = discovery.tools.groupingBy { it.name }.eachCount().filterValues { it == 1 }.keys
            val refreshedAt = System.currentTimeMillis()
            server.copy(
                tools = discovery.tools,
                enabledToolNames = server.enabledToolNames.intersect(availableNames),
                lastRefreshedAt = refreshedAt,
                lastCheckedAt = refreshedAt,
                lastHealthyAt = refreshedAt,
                lastError = null,
                lastProtocolVersion = discovery.protocolVersion,
                toolsExpireAt = discovery.cacheTtlMs?.let { ttl ->
                    if (ttl > Long.MAX_VALUE - refreshedAt) Long.MAX_VALUE else refreshedAt + ttl
                },
            )
        }

    class CatalogSnapshot(val catalog: McpHttpClient.Catalog, val credentialRevision: String?)

    private suspend fun catalogConnection(server: McpServerSetting): McpConnectionSnapshot {
        val connection = withContext(Dispatchers.IO) { requireNotNull(connections.connectionSnapshot(server.id)) }
        require(connection.server.sameConnectionAs(server)) { "MCP 连接已变化，请刷新" }
        return connection
    }

    suspend fun loadCatalog(server: McpServerSetting): CatalogSnapshot {
        val connection = catalogConnection(server)
        val catalog = inspect(connection) { it.discoverCatalog() }
        return CatalogSnapshot(catalog, connection.credentialRevision)
    }

    suspend fun previewCatalog(
        server: McpServerSetting,
        credentialRevision: () -> String?,
        operation: (McpClient) -> McpHttpClient.ContentPreview,
    ): McpHttpClient.ContentPreview {
        val connection = catalogConnection(server)
        require(connection.credentialRevision == credentialRevision()) { "MCP 凭据已变化，请刷新目录" }
        return inspect(connection, operation = operation)
    }

    suspend fun discoverCatalog(
        server: McpServerSetting,
        bearerToken: String?,
    ): McpHttpClient.Catalog = withClient(server, bearerToken) { client ->
        client.discoverCatalog()
    }

    suspend fun readResource(
        server: McpServerSetting,
        bearerToken: String?,
        uri: String,
    ): String = withClient(server, bearerToken) { client ->
        client.readResource(uri)
    }

    suspend fun refresh(serverId: String): McpServerSetting {
        val connection = requireNotNull(connections.connectionSnapshot(serverId)) {
            "MCP 服务器不存在"
        }
        val server = connection.server
        val refreshed = try {
            discover(connection)
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is RunStopSignal) throw failure
            try {
                connections.recordDiscoveryFailure(connection, McpFailureDiagnostics.describe(server, failure))
            } catch (recording: Exception) {
                if (recording is CancellationException || recording is RunStopSignal) throw recording
                failure.addSuppressed(recording)
            }
            throw failure
        }
        return connections.saveDiscovery(connection, refreshed)
            ?: error("MCP 配置已更改，请按当前配置重新刷新")
    }

    /** Explicit, user initiated tool probe used by the MCP detail screen. */
    suspend fun callTool(serverId: String, toolName: String, arguments: JSONObject): JSONObject {
        // Check before resolving credentials, which can refresh an OAuth token over the network.
        val saved = requireNotNull(connections.serverById(serverId)) { "MCP 服务器不存在" }
        require(saved.enabled) { "MCP 服务器已停用" }
        val connection = requireNotNull(connections.connectionSnapshot(serverId)) { "MCP 服务器不存在" }
        val server = connection.server
        require(server.enabled) { "MCP 服务器已停用" }
        require(server.id == saved.id && server.createdAt == saved.createdAt && server.sameConnectionAs(saved)) {
            "MCP 连接已变化，请刷新目录"
        }
        val tool = server.tools.singleOrNull { it.name == toolName }
            ?: error("工具不存在或名称重复，请修正服务后刷新")
        require(tool.name in server.enabledToolNames) { "请先启用此工具" }
        return withClient(server, connection.token, retryReadOnly = false, credential = connection.credential) { client ->
            client.callTool(tool, arguments)
        }
    }

    suspend fun restartLocal(serverId: String): McpServerSetting {
        withContext(Dispatchers.IO) { stopLocal(serverId) }
        return withContext(Dispatchers.IO) { refresh(serverId) }
    }

    suspend fun stopLocal(serverId: String): Boolean = McpProcessManager.stopAndAwait(serverId)

    suspend fun <T> inspect(
        connection: McpConnectionSnapshot,
        timeoutMillis: Long = 60_000L,
        operation: (McpClient) -> T,
    ): T = inspectMcpWithCredential(connection.server, connection.token, timeoutMillis, connection.credential, operation)

    /** Cancels HTTP/SSE on page disposal or the overall deadline, even with keepalive traffic. */
    suspend fun <T> inspect(
        server: McpServerSetting,
        bearerToken: String?,
        timeoutMillis: Long = 60_000L,
        operation: (McpClient) -> T,
    ): T {
        // Keep existing catalog callers working until they move to the snapshot overload.
        if (McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType) ||
            server.authorizationType == McpAuthorizationType.STDIO_ENV) {
            val connection = requireNotNull(connections.connectionSnapshot(server.id)) { "MCP 服务器不存在" }
            require(connection.server.createdAt == server.createdAt && connection.server.sameConnectionAs(server)) { "MCP 连接已变化，请刷新目录" }
            return inspect(connection, timeoutMillis, operation)
        }
        return inspectMcpWithCredential(server, bearerToken, timeoutMillis, null, operation)
    }

    private suspend fun <T> inspectMcpWithCredential(
        server: McpServerSetting,
        bearerToken: String?,
        timeoutMillis: Long,
        credential: McpCredential?,
        operation: (McpClient) -> T,
    ): T = withTimeout(timeoutMillis) {
        if (McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType)) validateMcpProtectedEndpoint(server)
        clients.ensureReady(server)
        suspendCancellableCoroutine { continuation ->
            val client = try {
                clients.create(server, bearerToken, credential = credential)
            } catch (failure: Exception) {
                continuation.resumeWithException(failure)
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { client.close() }
            CoroutineScope(continuation.context).launch(Dispatchers.IO) {
                try {
                    val result = client.use(operation)
                    continuation.resume(result)
                } catch (failure: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(failure)
                }
            }
        }
    }

    private suspend fun <T> withClient(
        server: McpServerSetting,
        bearerToken: String?,
        retryReadOnly: Boolean = true,
        credential: McpCredential? = null,
        operation: (McpClient) -> T,
    ): T {
        if (McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType)) validateMcpProtectedEndpoint(server)
        clients.ensureReady(server)
        var lastFailure: Throwable? = null
        repeat(2) { attempt ->
            val controller = RunExecutionScope.current()
            currentCoroutineContext().ensureActive()
            controller?.throwIfCancelled()
            val client = try {
                clients.create(server, bearerToken, credential = credential)
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is RunStopSignal) throw failure
                throw McpDiagnosticException(McpFailureDiagnostics.describe(server, failure), failure)
            }
            try {
                return client.use {
                    val cancellation = controller?.registerCancel(client::close)
                    try {
                        controller?.throwIfCancelled()
                        operation(client).also { controller?.throwIfCancelled() }
                    } finally {
                        cancellation?.close()
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is RunStopSignal) throw failure
                currentCoroutineContext().ensureActive()
                controller?.throwIfCancelled()
                lastFailure = failure
                if (retryReadOnly && attempt == 0 && McpFailureDiagnostics.retryable(failure)) return@repeat
                throw McpDiagnosticException(McpFailureDiagnostics.describe(server, failure), failure)
            }
        }
        throw McpDiagnosticException(McpFailureDiagnostics.describe(server, lastFailure), lastFailure)
    }
}

internal class McpDiagnosticException(
    message: String,
    cause: Throwable? = null,
) : java.io.IOException(message, cause)
