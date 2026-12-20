package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.repository.McpConnections
import io.github.mangi.nexo.data.repository.McpCredentialsUnavailable
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

class McpRunTool(
    val modelName: String,
    val server: McpServerSetting,
    val definition: McpToolDefinition,
    val bearerToken: String?,
    val resourceReader: Boolean = false,
    val credential: McpCredential? = null,
    val credentialRevision: String? = null,
    val oauthGrantRevision: String? = null,
) {
    fun matchesServer(current: McpServerSetting): Boolean =
        current.id == server.id && current.createdAt == server.createdAt && current.enabled &&
            current.sameConnectionAs(server) && (resourceReader || current.activeTools.any { it == definition })
}

/** Schemas are frozen for the run; revocation and connection changes apply immediately. */
class McpRunDirectory(
    tools: List<McpRunTool>,
) {
    private val nameCounts = tools.groupingBy(McpRunTool::modelName).eachCount()
    val tools = tools.filter { nameCounts[it.modelName] == 1 }
    private val byModelName = this.tools.associateBy(McpRunTool::modelName)

    fun resolve(modelName: String): McpRunTool? = byModelName[modelName]

    fun appendModelTools(destination: JSONArray) {
        tools.forEach { tool ->
            val description = buildString {
                append("MCP 服务器「").append(tool.server.name).append("」提供的工具（server.id=").append(tool.server.id).append("，@mcp:").append(tool.server.id).append("）")
                tool.definition.description.trim().takeIf { it.isNotBlank() }?.let {
                    append("。 ").append(it)
                }
            }
            destination.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.modelName)
                            .put("description", description)
                            .put("parameters", JSONObject(tool.definition.inputSchemaJson)),
                    ),
            )
        }
    }

    companion object {
        suspend fun configuredHttpUrls(connections: McpConnections): List<String> =
            connections.enabledServers().filter {
                it.enabled && McpPresetServerIds.visibleToAgent(it) &&
                    it.transportType == io.github.mangi.nexo.data.model.McpTransportType.HTTP
            }.map { it.url }.distinct()

        suspend fun load(connections: McpConnections, operations: McpServerOperations): McpRunDirectory {
            currentCoroutineContext().ensureActive()
            RunExecutionScope.current()?.throwIfCancelled()
            val projected = mutableListOf<McpRunTool>()
            val resourceReaders = mutableListOf<McpRunTool>()
            val now = System.currentTimeMillis()
            val discoveredServers = discoverMcpBatch(connections.enabledServers().filter { McpPresetServerIds.visibleToAgent(it) }, onHostFailure = { failure ->
                AndroidAgentLogger.warnThrottled("agent_mcp_discovery_host_failed") {
                    "MCP host excluded during preparation: type=${failure.safeLogType()}"
                }
            }) { listed ->
                currentCoroutineContext().ensureActive()
                RunExecutionScope.current()?.throwIfCancelled()
                val connection = try {
                    connections.connectionSnapshot(listed.id)
                } catch (_: McpCredentialsUnavailable) {
                    AndroidAgentLogger.warn("MCP server excluded: code=MCP_CREDENTIALS_UNAVAILABLE")
                    return@discoverMcpBatch null
                } ?: return@discoverMcpBatch null
                val configured = connection.server
                if (!configured.enabled || configured.id != listed.id || configured.createdAt != listed.createdAt ||
                    !configured.sameConnectionAs(listed)) return@discoverMcpBatch null
                val needsRefresh = configured.lastProtocolVersion == null || configured.toolsExpired(now)
                val server = if (needsRefresh) {
                    try {
                        val discovered = operations.discover(connection)
                        currentCoroutineContext().ensureActive()
                        RunExecutionScope.current()?.throwIfCancelled()
                        connections.saveDiscovery(connection, discovered)
                    } catch (failure: Exception) {
                        if (failure is CancellationException || failure is RunStopSignal) throw failure
                        RunExecutionScope.current()?.throwIfStopped()
                        AndroidAgentLogger.warn("MCP discovery excluded: type=${failure.safeLogType()}")
                        connections.recordDiscoveryFailure(connection, McpFailureDiagnostics.describe(configured, failure))
                        null
                    }
                        ?: return@discoverMcpBatch null
                } else {
                    configured
                }
                if (!server.enabled) return@discoverMcpBatch null
                server to connection
            }
            discoveredServers.filterNotNull().forEach { (server, connection) ->
                // A resource_link need not appear in resources/list. Keep this explicit adapter lazy;
                // actual resources/read support is checked by the server when the user invokes it.
                resourceReaders += resourceReader(server, connection.token, connection.credential, connection.credentialRevision, connection.oauthGrantRevision)
                server.activeTools.filter { McpToolGovernance.assess(it).accepted }.forEach { tool ->
                    projected += McpRunTool(
                        modelName = modelToolName(server.id, tool.name),
                        server = server,
                        definition = tool,
                        bearerToken = connection.token,
                        credential = connection.credential,
                        credentialRevision = connection.credentialRevision,
                        oauthGrantRevision = connection.oauthGrantRevision,
                    )
                }
            }
            // Keep the discovery/routing directory complete. Lazy activation bounds model schemas;
            // truncating here makes later enabled tools and resource links impossible to recover.
            projected += resourceReaders
            return McpRunDirectory(projected)
        }

        /** A local protocol adapter, never a server-declared executable tool. */
        fun resourceReader(server: McpServerSetting, bearerToken: String?, credential: McpCredential? = null,
            credentialRevision: String? = null, oauthGrantRevision: String? = null): McpRunTool {
            // This local resource reader is named by the host, not by the remote MCP server.
            val definitionName = "nexo_read_resource"
            return McpRunTool(
                modelName = "mcp__nexo_" + modelToolName(server.id, definitionName).removePrefix("mcp_"),
                server = server, bearerToken = bearerToken,
                resourceReader = true, credential = credential, credentialRevision = credentialRevision,
                oauthGrantRevision = oauthGrantRevision,
                definition = McpToolDefinition(definitionName,
                    description = "显式读取本服务器返回的resource_link URI并把实际内容保存为当前会话或会议成果。调用服务器的resources/read，使用该MCP连接认证，不读取浏览器Cookie。只传明确的资源URI，不会自动抓取正文链接。",
                    inputSchemaJson = JSONObject().put("type", "object").put("additionalProperties", false)
                        .put("properties", JSONObject().put("uri", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 4096)))
                        .put("required", JSONArray().put("uri")).toString()),
            )
        }

        fun modelToolName(serverId: String, toolName: String): String {
            val serverPart = serverId.filter(Char::isLetterOrDigit).take(8).ifBlank { "server" }
            val normalized = toolName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(30)
                .ifBlank { "tool" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$serverId\u0000$toolName".toByteArray())
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            return "mcp_${serverPart}_${normalized}_$digest"
        }

    }
}
