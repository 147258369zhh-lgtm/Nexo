package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.capability.CapabilityToolProvider
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.data.repository.McpConnectionSnapshot
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

class McpToolExecutor(
    private val snapshot: McpRunDirectory,
    private val available: suspend (McpRunTool) -> Boolean,
    private val refreshGrant: suspend (McpRunTool, String) -> McpConnectionSnapshot?,
    private val ensureReady: suspend (McpServerSetting, () -> Unit) -> Unit,
    private val awaitIfPaused: suspend () -> Unit,
    private val recipientCurrent: () -> Boolean,
    private val elicitation: (McpRunTool) -> ((JSONObject) -> JSONObject)?,
    private val recovery: (McpRunTool, AgentToolProtocol.ToolCall) -> McpRequestRecovery?,
    private val clientFactory: (McpRunTool, ((JSONObject) -> JSONObject)?, McpRequestRecovery?) -> McpClient,
) : CapabilityToolProvider {
    private val results = McpResultAdapter(snapshot)
    private data class PersistentStdioKey(
        val serverId: String,
        val credentialRevision: String?,
    )
    private val lifecycleLock = Any()
    private val clients = mutableSetOf<McpClient>()
    private val persistentStdioClients = mutableMapOf<PersistentStdioKey, McpClient>()
    private var closed = false

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        val tool = snapshot.resolve(toolCall.name) ?: return results.failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP 工具未在本次运行中启用",
        )
        val arguments = try {
            JSONObject(toolCall.argumentsJson.ifBlank { "{}" })
        } catch (_: org.json.JSONException) {
            return results.failure("INVALID_ARGUMENT", "MCP 工具参数不是 JSON object")
        }
        if (synchronized(lifecycleLock) { closed }) return results.failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
        val controller = RunExecutionScope.current()
        return try {
            awaitIfPaused()
            currentCoroutineContext().ensureActive()
            controller?.throwIfCancelled()
            if (!available(tool)) return results.failure("MCP_TOOL_UNAVAILABLE", "MCP 工具已停用或配置发生变化")
            if (tool.server.launchCommand.isNotBlank()) {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    ensureReady(tool.server) {
                        check(!synchronized(lifecycleLock) { closed }) { "MCP 工具执行器已关闭" }
                    }
                }
            }
            if (tool.server.launchCommand.isNotBlank() && !available(tool)) {
                return results.failure("MCP_TOOL_UNAVAILABLE", "MCP 工具已停用或配置发生变化")
            }
            val oauth = tool.oauthGrantRevision?.let { grant ->
                refreshGrant(tool, grant)
                    ?: return results.failure("MCP_TOOL_UNAVAILABLE", "MCP 授权已更改，请重新开始运行")
            }
            val activeTool = if (oauth == null) tool else McpRunTool(tool.modelName, oauth.server, tool.definition, oauth.token,
                tool.resourceReader, oauth.credential, oauth.credentialRevision, oauth.oauthGrantRevision)
            val elicitationHandler = elicitation(activeTool)
            val recoveryContext = recovery(activeTool, toolCall)
            val isPersistentStdio = activeTool.server.transportType == McpTransportType.STDIO
            val stdioKey = if (isPersistentStdio) PersistentStdioKey(activeTool.server.id, activeTool.credentialRevision) else null
            var staleStdioClient: McpClient? = null
            val client = try {
                synchronized(lifecycleLock) {
                    if (closed) return results.failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
                    if (stdioKey != null) {
                        val existing = persistentStdioClients[stdioKey]
                        val reusable = existing != null && ((existing as? McpStdioClient)?.isReusable() ?: true)
                        if (reusable) {
                            checkNotNull(existing)
                        } else {
                            if (existing != null) {
                                persistentStdioClients.remove(stdioKey)
                                clients.remove(existing)
                                staleStdioClient = existing
                            }
                            clientFactory(activeTool, elicitationHandler, recoveryContext).also { created ->
                                persistentStdioClients[stdioKey] = created
                                clients += created
                            }
                        }
                    } else {
                        clientFactory(activeTool, elicitationHandler, recoveryContext).also { clients += it }
                    }
                }
            } finally {
                // Even a failed replacement must release the evicted process.
                staleStdioClient?.let { closeClient(it) }
            }
            var cancellation: AutoCloseable? = null
            try {
                if (!isPersistentStdio) cancellation = controller?.registerCancel { release(client) }
                currentCoroutineContext().ensureActive()
                controller?.throwIfCancelled()
                if (!recipientCurrent()) {
                    return results.failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "MCP 连接或授权已变化，本次未发送数据")
                }
                val result = if (client is McpStdioClient) {
                    coroutineScope {
                        val callDeferred = async(start = CoroutineStart.LAZY) {
                            if (tool.resourceReader) {
                                val contents = client.readResourceContentsSuspend(
                                    uri = arguments.getString("uri"),
                                    elicitationOverride = elicitationHandler,
                                    recoveryOverride = recoveryContext,
                                )
                                JSONObject().put("resultType", "complete").put("content", JSONArray().apply {
                                    for (index in 0 until contents.length()) contents.optJSONObject(index)?.let { resource ->
                                        put(JSONObject().put("type", "resource").put("resource", resource))
                                    }
                                })
                            } else {
                                client.callToolSuspend(
                                    tool = tool.definition,
                                    arguments = arguments,
                                    elicitationOverride = elicitationHandler,
                                    recoveryOverride = recoveryContext,
                                )
                            }
                        }
                        val callCancellation = controller?.registerCancel { callDeferred.cancel() }
                        try {
                            callDeferred.await()
                        } finally {
                            callCancellation?.close()
                        }
                    }
                } else if (tool.resourceReader) {
                    val contents = client.readResourceContents(arguments.getString("uri"))
                    JSONObject().put("resultType", "complete").put("content", JSONArray().apply {
                        for (index in 0 until contents.length()) contents.optJSONObject(index)?.let { resource ->
                            put(JSONObject().put("type", "resource").put("resource", resource))
                        }
                    })
                } else {
                    client.callTool(tool.definition, arguments)
                }
                results.adaptResult(tool, result, client.protocolVersion).also { controller?.throwIfCancelled() }
            } finally {
                try {
                    cancellation?.close()
                } finally {
                    release(client, stdioKey)
                }
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) {
                controller?.throwIfCancelled()
                throw failure
            }
            if (failure is RunStopSignal) throw failure
            currentCoroutineContext().ensureActive()
            controller?.throwIfCancelled()
            if (failure is McpToolCallUnconfirmed) {
                return results.failure("ACTION_OUTCOME_UNKNOWN", "MCP 工具操作未取得确认回执。请核对远端状态，避免重复执行。",
                    outcomeUnknown = true)
            }
            results.failure("MCP_CALL_FAILED", McpFailureDiagnostics.describe(tool.server, failure))
        }
    }

    private fun release(client: McpClient, key: PersistentStdioKey? = null) {
        val owned = synchronized(lifecycleLock) {
            if (key != null && !closed && (client as? McpStdioClient)?.isReusable() != false) return
            if (key != null && persistentStdioClients[key] === client) persistentStdioClients.remove(key)
            clients.remove(client)
        }
        if (owned) closeClient(client)
    }

    private fun closeClient(client: McpClient) {
        try {
            client.close()
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("MCP client close failed: type=${failure.safeLogType()}")
        }
    }

    override fun contains(toolName: String): Boolean = snapshot.resolve(toolName) != null

    override fun close() {
        val closing = synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            val all = LinkedHashSet<McpClient>(clients.size + persistentStdioClients.size)
            all.addAll(clients)
            all.addAll(persistentStdioClients.values)
            clients.clear()
            persistentStdioClients.clear()
            all.toList()
        }
        closing.forEach(::closeClient)
    }
}
