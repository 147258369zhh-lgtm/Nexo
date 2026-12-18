package io.github.mangi.nexo.agent.mcp

import android.util.Base64
import io.github.mangi.nexo.agent.capability.CapabilityToolProvider
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.data.repository.McpCredentialsUnavailable
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import io.github.zhh_lgtm.nexo.application.api.HostAdapter
import io.github.zhh_lgtm.nexo.application.api.HostStatus
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.capability.RunHostIdentity

internal class McpRunTool(
    val modelName: String,
    val server: McpServerSetting,
    val definition: McpToolDefinition,
    val bearerToken: String?,
    val resourceReader: Boolean = false,
    val credential: McpCredential? = null,
    val credentialRevision: String? = null,
    val oauthGrantRevision: String? = null,
)

/** Schemas are frozen for the run; revocation and connection changes apply immediately. */
internal class McpRunSnapshot(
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

    fun hostAdapters(): List<HostAdapter> = tools.groupBy { it.server.id }.map { (serverId, serverTools) ->
        val server = serverTools.first().server
        object : HostAdapter {
            override val id = RunHostIdentity.of("mcp", serverId)
            override fun status() = HostStatus.READY
            override fun listTools(): List<ToolDescriptor> = serverTools.map { tool ->
                ToolDescriptor(
                    id = tool.modelName,
                    namespace = "mcp",
                    shortDescription = "MCP ${server.name}: ${tool.definition.description.take(160)}",
                    modelDescription = tool.definition.description.ifBlank { "MCP tool ${tool.definition.name}" },
                    inputSchemaRef = "mcp://${server.id}/${tool.definition.name}",
                    effectClass = EffectClass.HIGH_RISK,
                    replayPolicy = ReplayPolicy.REQUIRE_USER,
                    timeoutMs = 120_000,
                    hostKind = HostKind.MCP,
                )
            }
        }
    }

    fun bindings(): List<RunHostBinding> = tools.groupBy { it.server.id }.map { (_, rows) ->
        val snapshot = McpRunSnapshot(rows)
        val host = snapshot.hostAdapters().single()
        val schemas = JSONArray().also(snapshot::appendModelTools)
        RunHostBinding(host.id, host.listTools(), schemas, McpToolExecutor(snapshot), available = { name ->
            snapshot.resolve(name)?.let(::isToolStillAvailable) == true
        }, displayName = rows.first().server.name, recipient = recipient@ { name ->
            val tool = snapshot.resolve(name) ?: return@recipient null
            val server = tool.server
            JSONArray(listOf(server.createdAt, server.url, server.transportType, server.protocolMode,
                server.authorizationType, server.stdioCommand, JSONArray(server.stdioArguments), server.launchCommand,
                server.workingDirectory, server.executionTarget, server.linuxBackend,
                tool.credentialRevision, tool.oauthGrantRevision)).toString()
        })
    }

    companion object {
        val EMPTY = McpRunSnapshot(emptyList())

        suspend fun load(): McpRunSnapshot {
            val projected = mutableListOf<McpRunTool>()
            val resourceReaders = mutableListOf<McpRunTool>()
            val now = System.currentTimeMillis()
            val connections = discoverMcpBatch(McpServerRepository.enabledServers(), onHostFailure = { failure ->
                AndroidAgentLogger.warnThrottled("agent_mcp_discovery_host_failed") {
                    "MCP host excluded during preparation: type=${failure.safeLogType()}"
                }
            }) { listed ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.controller?.throwIfCancelled()
                val connection = try {
                    McpServerRepository.connectionSnapshot(listed.id)
                } catch (_: McpCredentialsUnavailable) {
                    AndroidAgentLogger.warn("MCP server excluded: code=MCP_CREDENTIALS_UNAVAILABLE")
                    return@discoverMcpBatch null
                } ?: return@discoverMcpBatch null
                val configured = connection.server
                if (!configured.enabled) return@discoverMcpBatch null
                val needsRefresh = configured.lastProtocolVersion == null || configured.toolsExpired(now)
                val server = if (needsRefresh) {
                    try {
                        val discovered = McpServerManager.discover(connection)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.controller?.throwIfCancelled()
                        McpServerRepository.saveDiscovery(connection, discovered)
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException ||
                            failure is io.github.mangi.nexo.agent.runtime.AgentRunCancelledException ||
                            failure is io.github.mangi.nexo.agent.runtime.AgentRunPauseException) throw failure
                        io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.controller?.throwIfStopped()
                        AndroidAgentLogger.warn("MCP discovery excluded: type=${failure.safeLogType()}")
                        McpServerRepository.recordDiscoveryFailure(connection, McpFailureDiagnostics.describe(configured, failure))
                        null
                    }
                        ?: return@discoverMcpBatch null
                } else {
                    configured
                }
                if (!server.enabled) return@discoverMcpBatch null
                server to connection
            }
            connections.filterNotNull().forEach { (server, connection) ->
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
            return McpRunSnapshot(projected)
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

        private fun modelToolName(serverId: String, toolName: String): String {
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

private fun McpRunTool.matchesServer(current: McpServerSetting): Boolean =
    current.createdAt == server.createdAt && current.enabled && current.sameConnectionAs(server) &&
        (resourceReader || current.activeTools.any { it == definition })

private suspend fun isToolStillAvailableSuspend(frozen: McpRunTool): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val grant = frozen.oauthGrantRevision
    if (grant != null) {
        val current = runCatching { McpServerRepository.oauthServerIfGrantCurrent(frozen.server.id, grant) }.getOrNull()
        return@withContext current?.let(frozen::matchesServer) == true
    }
    val connection = runCatching { McpServerRepository.connectionSnapshot(frozen.server.id) }.getOrNull()
    connection != null && frozen.matchesServer(connection.server) &&
        connection.token == frozen.bearerToken && connection.credentialRevision == frozen.credentialRevision
}

private fun isToolStillAvailable(frozen: McpRunTool): Boolean = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
    isToolStillAvailableSuspend(frozen)
}

internal class McpToolExecutor(
    private val snapshot: McpRunSnapshot,
    private val available: suspend (McpRunTool) -> Boolean = ::isToolStillAvailableSuspend,
    private val clientFactory: (McpRunTool, ((JSONObject) -> JSONObject)?, McpRecoveryContext?) -> McpClient = { activeTool, elicitation, recovery ->
        McpClientFactory.create(
            server = activeTool.server,
            bearerToken = activeTool.bearerToken,
            credential = activeTool.credential,
            elicitation = elicitation,
            recovery = recovery,
        )
    },
    private val appContextProvider: () -> android.content.Context? = { runCatching { McpServerRepository.appContext() }.getOrNull() },
) : CapabilityToolProvider {
    private data class PersistentStdioKey(
        val serverId: String,
        val credentialRevision: String?,
    )
    private val lifecycleLock = Any()
    private val clients = mutableSetOf<McpClient>()
    private val persistentStdioClients = mutableMapOf<PersistentStdioKey, McpClient>()
    private var closed = false

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        val tool = snapshot.resolve(toolCall.name) ?: return failure(
            code = "UNKNOWN_MCP_TOOL",
            message = "MCP 工具未在本次运行中启用",
        )
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "MCP 工具参数不是 JSON object") }
        if (synchronized(lifecycleLock) { closed }) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
        val controller = io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.controller
        return runCatching {
            controller?.awaitIfPaused()
            if (!available(tool)) return failure("MCP_TOOL_UNAVAILABLE", "MCP 工具已停用或配置发生变化")
            if (tool.server.launchCommand.isNotBlank()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    McpProcessManager.ensureReady(McpServerRepository.appContext(), tool.server) {
                        check(!synchronized(lifecycleLock) { closed }) { "MCP 工具执行器已关闭" }
                    }
                }
            }
            if (tool.server.launchCommand.isNotBlank() && !available(tool)) {
                return failure("MCP_TOOL_UNAVAILABLE", "MCP 工具已停用或配置发生变化")
            }
            val oauth = tool.oauthGrantRevision?.let { grant ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    McpServerRepository.oauthConnectionSnapshot(tool.server.id, grant)
                }?.takeIf { tool.matchesServer(it.server) }
                    ?: return failure("MCP_TOOL_UNAVAILABLE", "MCP 授权已更改，请重新开始运行")
            }
            val activeTool = if (oauth == null) tool else McpRunTool(tool.modelName, oauth.server, tool.definition, oauth.token,
                tool.resourceReader, oauth.credential, oauth.credentialRevision, oauth.oauthGrantRevision)
            val appContext = appContextProvider()
            val elicitationHandler: ((JSONObject) -> JSONObject)? = appContext?.let { ctx ->
                McpElicitationBridge(ctx, activeTool.server)::handle
            }
            val recoveryContext: McpRecoveryContext? = appContext?.let { ctx ->
                McpRecoveryContext(ctx, activeTool, toolCall)
            }
            val isPersistentStdio = activeTool.server.transportType == McpTransportType.STDIO
            val stdioKey = if (isPersistentStdio) PersistentStdioKey(activeTool.server.id, activeTool.credentialRevision) else null
            var staleStdioClient: McpClient? = null
            val client = synchronized(lifecycleLock) {
                if (closed) return failure("MCP_EXECUTOR_CLOSED", "MCP 工具执行器已关闭")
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
            staleStdioClient?.let { runCatching { it.close() } }
            val cancellation = if (isPersistentStdio) null else controller?.register(client::close)
            try {
                controller?.throwIfCancelled()
                if (!io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.isEgressRecipientCurrent()) {
                    return failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "MCP 连接或授权已变化，本次未发送数据")
                }
                val result = if (client is McpStdioClient) {
                    coroutineScope {
                        val callDeferred = async {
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
                        val callCancellation = controller?.register { callDeferred.cancel() }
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
                adaptResult(tool, result, client.protocolVersion).also { controller?.throwIfCancelled() }
            } finally {
                cancellation?.close()
                if (!isPersistentStdio) {
                    synchronized(lifecycleLock) { clients.remove(client) }
                    client.close()
                } else {
                    val shouldEvict = synchronized(lifecycleLock) {
                        val dead = (client as? McpStdioClient)?.isReusable() == false
                        if (closed || dead) {
                            if (stdioKey != null && persistentStdioClients[stdioKey] === client) {
                                persistentStdioClients.remove(stdioKey)
                            }
                            clients.remove(client)
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldEvict) runCatching { client.close() }
                }
            }
        }.getOrElse { failure ->
            if (failure is kotlinx.coroutines.CancellationException) {
                controller?.throwIfCancelled()
                throw failure
            }
            if (failure is io.github.mangi.nexo.agent.runtime.AgentRunCancelledException ||
                failure is io.github.mangi.nexo.agent.runtime.AgentRunPauseException) throw failure
            controller?.throwIfCancelled()
            if (failure is McpToolCallUnconfirmed) {
                return failure("ACTION_OUTCOME_UNKNOWN", "MCP 工具操作未取得确认回执。请核对远端状态，避免重复执行。",
                    outcomeUnknown = true)
            }
            failure("MCP_CALL_FAILED", McpFailureDiagnostics.describe(tool.server, failure))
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
        closing.forEach { runCatching { it.close() } }
    }

    internal fun adaptResult(tool: McpRunTool, result: JSONObject, protocolVersion: String?): AgentToolProtocol.ToolResult {
        val resultType = result.optString("resultType")
        if (resultType == "input_required") {
            return failure(
                code = "MCP_INPUT_REQUIRED_UNSUPPORTED",
                message = "MCP 补充输入未完成：协议适配未取得可恢复结果，请查看该运行的追问记录",
            )
        }
        if (protocolVersion == McpProtocolMode.LATEST && resultType != "complete") {
            return failure(
                code = "MCP_RESULT_TYPE_UNSUPPORTED",
                message = "MCP 工具返回了不支持的结果类型",
            )
        }
        val content = result.optJSONArray("content") ?: JSONArray()
        val textItems = JSONArray()
        val images = mutableListOf<AgentToolProtocol.ModelImage>()
        val files = mutableListOf<AgentToolProtocol.ToolFile>()
        var fileBytes = 0L
        fun attachment(name: String, mime: String, bytes: ByteArray): Boolean {
            if (result.optBoolean("isError", false) || files.size >= 8 || bytes.isEmpty() || bytes.size > 8 * 1024 * 1024 || fileBytes + bytes.size > 16 * 1024 * 1024) return false
            files += AgentToolProtocol.ToolFile(name, mime.take(120), bytes); fileBytes += bytes.size; return true
        }
        var textBytes = 0
        var imageBytes = 0
        var truncated = false
        var omittedItems = 0
        for (index in 0 until content.length()) {
            val item = content.optJSONObject(index) ?: continue
            when (item.optString("type")) {
                "text" -> {
                    val text = item.optString("text")
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (remaining > 0) {
                        val bounded = text.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < text.length) truncated = true
                    } else if (text.isNotEmpty()) {
                        truncated = true
                    }
                }
                "image" -> {
                    val mimeType = item.optString("mimeType")
                    val data = item.optString("data")
                    if (!mimeType.startsWith("image/") || data.isBlank()) {
                        omittedItems += 1
                        continue
                    }
                    val decoded = if (data.length <= MAX_IMAGE_BYTES * 2) runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() else null
                    val bytes = decoded?.size
                    if (bytes == null || bytes <= 0 || imageBytes + bytes > MAX_IMAGE_BYTES) {
                        omittedItems += 1
                        continue
                    }
                    images += AgentToolProtocol.ModelImage(
                        reference = "data:$mimeType;base64,$data",
                        mimeType = mimeType,
                        bytes = bytes,
                        source = "mcp",
                    )
                    imageBytes += bytes
                    attachment("image-${index + 1}." + when (mimeType) { "image/jpeg" -> "jpg"; "image/webp" -> "webp"; "image/png" -> "png"; else -> "bin" }, mimeType, decoded)
                }
                "resource" -> {
                    val resource = item.optJSONObject("resource")
                    val binary = resource?.optString("blob")?.takeIf { it.isNotBlank() && it.length <= 12 * 1024 * 1024 }
                    val embedded = if (binary != null) runCatching { Base64.decode(binary, Base64.DEFAULT) }.getOrNull()
                        else (resource?.opt("text") as? String)?.takeIf { it.toByteArray(Charsets.UTF_8).size <= 8 * 1024 * 1024 }?.toByteArray(Charsets.UTF_8)
                    val saved = embedded != null && attachment(resource?.optString("uri").orEmpty().substringAfterLast('/').ifBlank { "resource-${index + 1}" },
                        resource?.optString("mimeType").orEmpty().ifBlank { if (binary == null) "text/plain" else "application/octet-stream" }, embedded)
                    val resourceText = resource?.optString("text").orEmpty()
                    val remaining = MAX_TEXT_BYTES - textBytes
                    if (resourceText.isNotBlank() && remaining > 0) {
                        val bounded = resourceText.takeUtf8Bytes(remaining)
                        textItems.put(bounded)
                        textBytes += bounded.toByteArray().size
                        if (bounded.length < resourceText.length) truncated = true
                    } else if (!saved && (resource?.has("blob") == true || resourceText.isNotBlank())) {
                        omittedItems += 1
                    }
                }
                "resource_link" -> {
                    val uri = item.optString("uri")
                    if (uri.isNotBlank()) {
                        val label = item.optString("name").ifBlank { item.optString("title") }
                        val reader = snapshot.tools.firstOrNull { it.resourceReader && it.server.id == tool.server.id }?.modelName
                        val rendered = (if (label.isBlank()) uri else "$label: $uri") +
                            reader?.let { "\n读取并归档该资源请显式调用 $it，uri 参数使用上述地址。" }.orEmpty()
                        val remaining = MAX_TEXT_BYTES - textBytes
                        if (remaining > 0) {
                            val bounded = rendered.takeUtf8Bytes(remaining)
                            textItems.put(bounded)
                            textBytes += bounded.toByteArray().size
                            if (bounded.length < rendered.length) truncated = true
                        } else {
                            truncated = true
                        }
                    } else {
                        omittedItems += 1
                    }
                }
                "audio" -> {
                    val mime = item.optString("mimeType")
                    val data = item.optString("data")
                    val bytes = if (mime.startsWith("audio/") && data.length <= 12 * 1024 * 1024) runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() else null
                    if (bytes == null || !attachment("audio-${index + 1}." + when (mime) { "audio/wav" -> "wav"; "audio/mpeg" -> "mp3"; "audio/ogg" -> "ogg"; else -> "bin" }, mime, bytes)) omittedItems++
                }
                else -> omittedItems += 1
            }
        }
        val payload = JSONObject()
            .put("ok", !result.optBoolean("isError", false))
            .put("server", tool.server.name)
            .put("tool", tool.definition.name)
            .put("content", textItems)
        result.opt("structuredContent")?.takeUnless { it == JSONObject.NULL }?.let { structured ->
            val encoded = structured.toString()
            if (encoded.toByteArray().size <= MAX_STRUCTURED_BYTES) {
                payload.put("structured_content", structured)
            } else {
                truncated = true
            }
        }
        if (truncated) payload.put("truncated", true)
        if (omittedItems > 0) payload.put("omitted_items", omittedItems)
        if (result.optBoolean("isError", false)) payload.put("code", "MCP_TOOL_ERROR")
        return AgentToolProtocol.ToolResult(
            content = payload.toString(),
            images = images,
            sensitive = true,
            files = files,
        )
    }

    private fun failure(code: String, message: String, outcomeUnknown: Boolean = false): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .apply { if (outcomeUnknown) put("outcome_unknown", true) }
                .toString(),
            sensitive = true,
        )

    private fun String.takeUtf8Bytes(maxBytes: Int): String {
        if (toByteArray().size <= maxBytes) return this
        var low = 0
        var high = length
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (substring(0, middle).toByteArray().size <= maxBytes) low = middle else high = middle - 1
        }
        return substring(0, low)
    }

    private companion object {
        const val MAX_TEXT_BYTES = 64 * 1024
        const val MAX_STRUCTURED_BYTES = 64 * 1024
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    }
}

internal class RoutingToolExecutor(
    private val local: AgentToolProtocol.ToolExecutor,
    private val providers: List<CapabilityToolProvider>,
) : AgentToolProtocol.ToolExecutor, AutoCloseable {
    constructor(
        local: AgentToolProtocol.ToolExecutor,
        mcp: McpToolExecutor,
    ) : this(local, listOf(mcp))

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult =
        providers.firstOrNull { it.contains(toolCall.name) }?.execute(toolCall)
            ?: local.execute(toolCall)

    override fun close() {
        providers.forEach { provider -> runCatching { provider.close() } }
        (local as? AutoCloseable)?.let { runCatching { it.close() } }
    }
}
