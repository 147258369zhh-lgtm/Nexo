package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.mangi.nexo.agent.capability.guardSingleHttpDispatch
import io.github.mangi.nexo.agent.capability.SingleHttpDispatch
import io.github.mangi.nexo.agent.capability.withSingleHttpDispatch
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import java.net.Proxy
import java.net.UnknownHostException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

class McpHttpClient(
    private val server: McpServerSetting,
    bearerToken: String?,
    private val elicitation: ((JSONObject) -> JSONObject)? = null,
    private val recovery: McpRequestRecovery? = null,
    credential: McpCredential? = null,
) : McpClient {
    data class Discovery(
        val protocolVersion: String,
        val tools: List<McpToolDefinition>,
        val cacheTtlMs: Long?,
    )

    data class ResourceSummary(
        val uri: String,
        val name: String,
        val description: String,
        val mimeType: String,
    )

    data class PromptSummary(
        val name: String,
        val title: String,
        val description: String,
        val arguments: List<String>,
        val argumentDefinitions: List<PromptArgument> = emptyList(),
    )

    data class PromptArgument(val name: String, val description: String, val required: Boolean)

    data class ContentPreview(val text: String, val truncated: Boolean, val omittedItems: Int)

    data class Catalog(
        val resources: List<ResourceSummary>,
        val prompts: List<PromptSummary>,
        val resourcesSupported: Boolean = true,
        val promptsSupported: Boolean = true,
        val resourcesTruncated: Boolean = false,
        val promptsTruncated: Boolean = false,
    )

    private data class CatalogPageList<T>(val values: List<T>, val truncated: Boolean)

    private data class ToolList(
        val tools: List<McpToolDefinition>,
        val cacheTtlMs: Long?,
    )

    private data class WireResponse(
        val json: JSONObject?,
        val sessionId: String?,
    )

    private val authorization = McpHttpAuthorization.create(server, bearerToken, credential)
    private val publicCredentialEndpoint = server.authorizationType == McpAuthorizationType.OAUTH ||
        ((server.authorizationType == McpAuthorizationType.BEARER || server.authorizationType == McpAuthorizationType.HEADERS) &&
            McpEndpointPolicy.isTencentMeetingEndpoint(server))
    private val protected = publicCredentialEndpoint || McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType)
    private val httpClient get() = if (publicCredentialEndpoint) publicCredentialHttpClient else toolHttpClient
    private val requestIds = AtomicLong(1)
    private val toolHeadersByName = mutableMapOf<String, McpToolHeaders>()
    private val lifecycleLock = Any()
    private var activeCall: Call? = null
    private val reverseCalls = mutableSetOf<Call>()
    private var closed = false
    @Volatile
    private var negotiatedVersion: String? = null
    @Volatile
    private var legacySessionId: String? = null
    @Volatile
    private var legacySseTransport: McpLegacySseTransport? = null
    private var serverCapabilities: JSONObject? = null
    override val protocolVersion: String? get() = negotiatedVersion

    override fun discoverTools(): Discovery {
        if (McpLegacySseTransport.isExplicitSseEndpoint(authorization.endpointUrl)) {
            return discoverLegacy()
        }
        val requestedMode = server.protocolMode
        if (requestedMode == McpProtocolMode.LEGACY) return discoverLegacy()
        if (requestedMode == McpProtocolMode.LATEST) return discoverLatest()
        return try {
            discoverLatest()
        } catch (failure: McpProtocolCompatibilityException) {
            discoverLegacy()
        }
    }

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val version = negotiatedVersion ?: when (server.protocolMode) {
            McpProtocolMode.LEGACY -> initializeLegacy()
            McpProtocolMode.LATEST -> McpProtocolMode.LATEST.also { negotiatedVersion = it }
            else -> when (server.lastProtocolVersion) {
                in SUPPORTED_LEGACY_PROTOCOL_VERSIONS -> initializeLegacy()
                McpProtocolMode.LATEST -> McpProtocolMode.LATEST.also { negotiatedVersion = it }
                // Negotiate with a read, before submitting a potentially effectful tool.
                else -> discoverTools().protocolVersion
            }
        }
        val parameterHeaders = if (version == McpProtocolMode.LATEST) {
            toolHeadersByName.getOrPut(tool.name) {
                McpToolHeaders.fromSchema(JSONObject(tool.inputSchemaJson))
            }.extract(arguments)
        } else {
            emptyMap()
        }
        val base = JSONObject().put("name", tool.name).put("arguments", arguments)
        fun invoke(sessionId: String?): JSONObject {
            fun send(params: JSONObject): JSONObject = unwrapResult(requireNotNull(request("tools/call", params, version, sessionId, tool.name, parameterHeaders).json) { "MCP 工具返回为空" })
            val initial = send(base)
            return if (version == McpProtocolMode.LATEST) McpInputRoundTrips.complete(initial, base, elicitation, recovery, "tools/call", send = ::send) else initial
        }
        // An effectful call is never blindly repeated after a lost/expired legacy session.
        if (version in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) initializeLegacy()
        return invoke(if (version in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) legacySessionId else null)
    }

    override fun resumeRequest(method: String, params: JSONObject): JSONObject {
        require(server.protocolMode != McpProtocolMode.LEGACY && method in setOf("tools/call", "resources/read", "prompts/get"))
        require(params.optString("requestState").isNotEmpty()) { "MCP_OPAQUE_STATE_REQUIRED" }
        negotiatedVersion = McpProtocolMode.LATEST
        val headers = if (method == "tools/call") recovery?.inputSchemaJson?.let { schema ->
            McpToolHeaders.fromSchema(JSONObject(schema)).extract(params.getJSONObject("arguments"))
        }.orEmpty() else emptyMap()
        return unwrapResult(requireNotNull(request(method, params, McpProtocolMode.LATEST, null, params.optString("name").takeIf(String::isNotBlank), headers).json))
    }

    /** Optional MCP resources and prompt templates are browsed separately from model tools. */
    override fun discoverCatalog(): Catalog {
        initializeForCatalog()
        val resources = optionalCatalog("resources") {
            listResources()
        }
        val prompts = optionalCatalog("prompts") {
            listPrompts()
        }
        return Catalog(
            resources = resources?.values.orEmpty(),
            prompts = prompts?.values.orEmpty(),
            resourcesSupported = resources != null,
            promptsSupported = prompts != null,
            resourcesTruncated = resources?.truncated ?: false,
            promptsTruncated = prompts?.truncated ?: false,
        )
    }

    override fun readResource(uri: String): String {
        return readResourcePreview(uri).text
    }

    override fun readResourcePreview(uri: String): ContentPreview {
        return McpContentPreview.fromResources(readResourceContents(uri), MAX_RESOURCE_READ_BYTES)
    }

    override fun readResourceContents(uri: String): JSONArray {
        require(uri.isNotBlank() && uri.length <= MAX_URI_CHARS) { "MCP 资源地址无效" }
        require(uri.none(Char::isISOControl)) { "MCP 资源地址无效" }
        val result = catalogRequest(
            method = "resources/read",
            params = JSONObject().put("uri", uri),
        )
        return result.optJSONArray("contents") ?: error("MCP 资源响应缺少 contents")
    }

    override fun getPrompt(prompt: PromptSummary, arguments: Map<String, String>): ContentPreview {
        require(prompt.name.isNotBlank() && prompt.name.length <= MAX_TITLE_CHARS) { "MCP 提示模板名称无效" }
        val declared = prompt.argumentDefinitions.map { it.name }.ifEmpty { prompt.arguments }.toSet()
        require(arguments.keys.all { it in declared }) { "MCP 提示模板参数未声明" }
        require(prompt.argumentDefinitions.none { it.required && arguments[it.name].isNullOrBlank() }) {
            "请填写提示模板的必填参数"
        }
        require(arguments.values.sumOf { it.toByteArray().size.toLong() } <= MAX_RESOURCE_READ_BYTES) { "MCP 提示模板参数过长" }
        val result = catalogRequest(
            "prompts/get",
            JSONObject().put("name", prompt.name).put("arguments", JSONObject(arguments)),
            prompt.name,
        )
        val messages = result.optJSONArray("messages") ?: error("MCP 提示模板响应缺少 messages")
        return McpContentPreview.fromPrompt(messages, MAX_RESOURCE_READ_BYTES)
    }

    override fun close() {
        val call: Call?
        val sessionId: String?
        val protocolVersion: String?
        val nested: List<Call>
        val sse: McpLegacySseTransport?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            call = activeCall
            activeCall = null
            nested = reverseCalls.toList()
            reverseCalls.clear()
            sessionId = legacySessionId
            legacySessionId = null
            sse = legacySseTransport
            legacySseTransport = null
            protocolVersion = negotiatedVersion
        }
        call?.cancel()
        nested.forEach(Call::cancel)
        sse?.close()
        if (sse == null && sessionId != null && protocolVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) {
            releaseLegacySession(sessionId, requireNotNull(protocolVersion))
        }
    }

    private fun discoverLatest(): Discovery {
        return try {
            val listed = listTools(McpProtocolMode.LATEST, sessionId = null)
            negotiatedVersion = McpProtocolMode.LATEST
            Discovery(McpProtocolMode.LATEST, listed.tools, listed.cacheTtlMs)
        } catch (failure: McpHttpStatusException) {
            if (
                failure.code in LEGACY_FALLBACK_HTTP_STATUSES &&
                failure.jsonRpcCode !in MODERN_JSON_RPC_ERRORS
            ) {
                throw McpProtocolCompatibilityException(failure)
            }
            throw failure
        } catch (failure: McpJsonRpcException) {
            if (failure.code in LEGACY_FALLBACK_JSON_RPC_ERRORS) {
                throw McpProtocolCompatibilityException(failure)
            }
            throw failure
        }
    }

    private fun discoverLegacy(): Discovery {
        val listed = withLegacySessionRetry { sessionId ->
            listTools(requireNotNull(negotiatedVersion), sessionId)
        }
        return Discovery(requireNotNull(negotiatedVersion), listed.tools, cacheTtlMs = null)
    }

    private fun initializeForCatalog(): String {
        negotiatedVersion?.let { return it }
        if (McpLegacySseTransport.isExplicitSseEndpoint(authorization.endpointUrl)) {
            return initializeLegacy()
        }
        return when (server.protocolMode) {
            McpProtocolMode.LEGACY -> initializeLegacy()
            McpProtocolMode.LATEST -> McpProtocolMode.LATEST.also { negotiatedVersion = it }
            else -> if (server.lastProtocolVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) initializeLegacy()
                else McpProtocolMode.LATEST.also { negotiatedVersion = it }
        }
    }

    private fun <T> optionalCatalog(capability: String, block: () -> T): T? {
        if (serverCapabilities?.has(capability) == false) return null
        return try {
            block()
        } catch (failure: McpJsonRpcException) {
            if (failure.code == -32601) null else throw failure
        } catch (failure: McpHttpStatusException) {
            if (failure.jsonRpcCode == -32601) null else throw failure
        }
    }

    private fun catalogRequest(method: String, params: JSONObject, name: String? = null): JSONObject {
        var version = initializeForCatalog()
        fun invoke(sessionId: String?): JSONObject {
            val response = request(method, params, version, sessionId, name).json
                ?: error("MCP $method 返回为空")
            val initial = unwrapResult(response)
            val result = if (version == McpProtocolMode.LATEST && method in setOf("resources/read", "prompts/get")) {
                McpInputRoundTrips.complete(initial, params, elicitation, recovery, method) { retry ->
                    unwrapResult(requireNotNull(request(method, retry, version, sessionId, name).json))
                }
            } else initial
            if (version == McpProtocolMode.LATEST) {
                if (!result.has("resultType") || result.isNull("resultType")) {
                    throw McpProtocolCompatibilityException(IOException("MCP $method 返回了旧协议结果"))
                }
                require(result.optString("resultType") == "complete") { "MCP $method 返回了不支持的结果类型" }
            }
            return result
        }
        if (version in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) return withLegacySessionRetry(::invoke)
        return try {
            invoke(null)
        } catch (failure: Exception) {
            val compatible = when (failure) {
                is McpProtocolCompatibilityException -> true
                is McpHttpStatusException -> failure.code in LEGACY_FALLBACK_HTTP_STATUSES &&
                    failure.jsonRpcCode !in MODERN_JSON_RPC_ERRORS
                is McpJsonRpcException -> failure.code in LEGACY_CATALOG_FALLBACK_JSON_RPC_ERRORS
                else -> false
            }
            if (server.protocolMode != McpProtocolMode.AUTO || !compatible) throw failure
            negotiatedVersion = null
            version = initializeLegacy()
            withLegacySessionRetry(::invoke)
        }
    }

    private fun listResources(): CatalogPageList<ResourceSummary> =
        listCatalogPages("resources/list", "resources", MAX_DISCOVERED_RESOURCES) { item ->
            val uri = item.opt("uri") as? String
            require(uri != null && uri.isNotBlank() && uri.length <= MAX_URI_CHARS) { "MCP 资源地址无效" }
            ResourceSummary(
                uri = uri,
                name = item.optString("name").ifBlank { item.optString("title") }.take(MAX_TITLE_CHARS),
                description = item.optString("description").take(MAX_DESCRIPTION_CHARS),
                mimeType = item.optString("mimeType").take(MAX_MIME_CHARS),
            )
        }

    private fun listPrompts(): CatalogPageList<PromptSummary> =
        listCatalogPages("prompts/list", "prompts", MAX_DISCOVERED_PROMPTS) { item ->
            val arguments = item.optJSONArray("arguments") ?: JSONArray()
            val promptName = item.opt("name") as? String
            require(promptName != null && promptName.isNotBlank() && promptName.length <= MAX_TITLE_CHARS) { "MCP 提示模板名称无效" }
            require(arguments.length() <= MAX_PROMPT_ARGUMENTS) { "MCP 提示模板参数过多" }
            val definitions = (0 until arguments.length()).map { index ->
                val argument = arguments.getJSONObject(index)
                val name = argument.opt("name") as? String
                require(name != null && name.isNotBlank() && name.length <= MAX_TITLE_CHARS) { "MCP 提示模板参数名称无效" }
                require(!argument.has("required") || argument.opt("required") is Boolean) { "MCP 提示模板必填标记无效" }
                PromptArgument(name, argument.optString("description").take(MAX_DESCRIPTION_CHARS), argument.optBoolean("required"))
            }
            require(definitions.map { it.name }.distinct().size == definitions.size) { "MCP 提示模板参数名称重复" }
            PromptSummary(
                name = promptName,
                title = item.optString("title").ifBlank { item.optString("name") }.take(MAX_TITLE_CHARS),
                description = item.optString("description").take(MAX_DESCRIPTION_CHARS),
                arguments = definitions.map { it.name },
                argumentDefinitions = definitions,
            )
        }

    private fun <T> listCatalogPages(
        method: String,
        key: String,
        maxItems: Int,
        parse: (JSONObject) -> T,
    ): CatalogPageList<T> {
        val values = mutableListOf<T>()
        var cursor: String? = null
        val visitedCursors = mutableSetOf<String>()
        repeat(MAX_LIST_PAGES) {
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            val result = catalogRequest(method, params)
            val page = result.optJSONArray(key) ?: error("MCP $method 响应缺少 $key")
            var pageTruncated = false
            for (index in 0 until page.length()) {
                if (values.size >= maxItems) {
                    pageTruncated = true
                    break
                }
                values += parse(page.getJSONObject(index))
            }
            val next = result.opt("nextCursor")
            require(next == null || next == JSONObject.NULL || next is String) { "MCP 分页游标无效" }
            cursor = (next as? String)?.takeIf(String::isNotBlank)
            cursor?.let {
                require(it.length <= MAX_URI_CHARS && visitedCursors.add(it)) { "MCP 分页游标重复或无效" }
            }
            if (cursor == null || values.size >= maxItems) {
                return CatalogPageList(values, pageTruncated || cursor != null)
            }
        }
        return CatalogPageList(values, truncated = true)
    }

    private fun <T> withLegacySessionRetry(block: (String?) -> T): T {
        initializeLegacy()
        val sessionId = legacySessionId
        return try {
            block(sessionId)
        } catch (failure: McpHttpStatusException) {
            if (sessionId == null || failure.code != 404) throw failure
            legacySessionId = null
            negotiatedVersion = null
            initializeLegacy()
            block(legacySessionId)
        }
    }

    private fun initializeLegacy(): String {
        val currentVersion = negotiatedVersion
        if (currentVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) {
            return requireNotNull(currentVersion)
        }
        if (McpLegacySseTransport.isExplicitSseEndpoint(authorization.endpointUrl)) {
            return initializeLegacySse()
        }
        val initialized = try {
            request(
                method = "initialize",
                params = JSONObject()
                    .put("protocolVersion", McpProtocolMode.LEGACY)
                    .put("capabilities", McpInputRoundTrips.capabilities(elicitation != null))
                    .put(
                        "clientInfo",
                        JSONObject().put("name", "Nexo").put("version", CLIENT_VERSION),
                    ),
                protocolVersion = McpProtocolMode.LEGACY,
                sessionId = null,
            )
        } catch (failure: McpHttpStatusException) {
            val trySse = failure.code in setOf(404, 405) ||
                (failure.code == 400 && McpLegacySseTransport.isMessageEndpoint(authorization.endpointUrl))
            if (!trySse) throw failure
            return try {
                initializeLegacySse()
            } catch (_: Exception) {
                throw failure
            }
        }
        return finishLegacyInitialization(initialized)
    }

    private fun initializeLegacySse(): String {
        val transport = McpLegacySseTransport(
            httpClient = httpClient,
            authorization = authorization,
            protectedEndpoint = protected,
            elicitation = elicitation,
        )
        try {
            transport.connect()
            val accepted = synchronized(lifecycleLock) {
                if (closed) {
                    false
                } else {
                    legacySseTransport?.close()
                    legacySseTransport = transport
                    true
                }
            }
            if (!accepted) {
                transport.close()
                error("MCP 客户端已关闭")
            }
            val initialized = request(
                method = "initialize",
                params = JSONObject()
                    .put("protocolVersion", McpLegacySseTransport.SSE_PROTOCOL_VERSION)
                    .put("capabilities", McpInputRoundTrips.capabilities(elicitation != null))
                    .put(
                        "clientInfo",
                        JSONObject().put("name", "Nexo").put("version", CLIENT_VERSION),
                    ),
                protocolVersion = McpLegacySseTransport.SSE_PROTOCOL_VERSION,
                sessionId = null,
            )
            return finishLegacyInitialization(initialized)
        } catch (failure: Exception) {
            synchronized(lifecycleLock) {
                if (legacySseTransport === transport) legacySseTransport = null
            }
            transport.close()
            throw failure
        }
    }

    private fun finishLegacyInitialization(initialized: WireResponse): String {
        val initializeResult = unwrapResult(
            requireNotNull(initialized.json) { "MCP initialize 返回为空" }
        )
        serverCapabilities = initializeResult.optJSONObject("capabilities") ?: JSONObject()
        val protocolVersion = initializeResult.optString("protocolVersion")
        require(protocolVersion in SUPPORTED_LEGACY_PROTOCOL_VERSIONS) {
            "MCP 服务器返回了不支持的协议版本"
        }
        val newSessionId = initialized.sessionId
        val accepted = synchronized(lifecycleLock) {
            if (closed) {
                false
            } else {
                legacySessionId = newSessionId
                true
            }
        }
        if (!accepted) {
            newSessionId?.let { releaseLegacySession(it, protocolVersion) }
            error("MCP 客户端已关闭")
        }
        notification(
            method = "notifications/initialized",
            protocolVersion = protocolVersion,
            sessionId = legacySessionId,
        )
        negotiatedVersion = protocolVersion
        return protocolVersion
    }

    private fun listTools(protocolVersion: String, sessionId: String?): ToolList {
        val tools = mutableListOf<McpToolDefinition>()
        var cursor: String? = null
        var cacheTtlMs: Long? = null
        var catalogChars = 0L
        val seenCursors = mutableSetOf<String>()
        repeat(MAX_TOOL_LIST_PAGES) {
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            val response = request(
                method = "tools/list",
                params = params,
                protocolVersion = protocolVersion,
                sessionId = sessionId,
            ).json ?: error("MCP tools/list 返回为空")
            val result = unwrapResult(response)
            if (protocolVersion == McpProtocolMode.LATEST) {
                // 旧服务可能忽略现代协议元数据并仍以 200 返回，
                // 此时需要改走 initialize 协商。
                if (!result.has("resultType") || result.isNull("resultType")) {
                    throw McpProtocolCompatibilityException(
                        IOException("MCP tools/list 返回了旧协议结果")
                    )
                }
                require(result.optString("resultType") == "complete") {
                    "MCP tools/list 返回了不支持的结果类型"
                }
                val pageTtl = result.nullableLong("ttlMs")?.coerceAtLeast(0L) ?: 0L
                cacheTtlMs = cacheTtlMs?.let { minOf(it, pageTtl) } ?: pageTtl
            }
            val page = result.optJSONArray("tools") ?: JSONArray()
            for (index in 0 until page.length()) {
                val item = page.optJSONObject(index) ?: continue
                if (tools.size >= MAX_DISCOVERED_TOOLS) throw McpToolCatalogLimitException("工具数超过 $MAX_DISCOVERED_TOOLS")
                catalogChars += item.toString().length
                if (catalogChars > MAX_TOOL_CATALOG_CHARS) throw McpToolCatalogLimitException("工具定义总量超限")
                tools += parseTool(item)
            }
            val next = result.optString("nextCursor").takeIf { it.isNotBlank() }
                ?: return ToolList(tools, cacheTtlMs)
            if (!seenCursors.add(next)) throw McpToolCatalogLimitException("服务返回了重复分页游标")
            cursor = next
        }
        throw McpToolCatalogLimitException("工具列表超过 $MAX_TOOL_LIST_PAGES 页")
    }

    private fun parseTool(source: JSONObject): McpToolDefinition {
        val name = source.optString("name").trim()
        val schema = source.optJSONObject("inputSchema")
        val annotations = source.optJSONObject("annotations")
        return McpToolDefinition(
            name = name,
            title = source.optString("title").ifBlank {
                annotations?.optString("title").orEmpty()
            }.take(MAX_TITLE_CHARS),
            description = source.optString("description").take(MAX_DESCRIPTION_CHARS),
            inputSchemaJson = (schema ?: JSONObject()).toString(),
            readOnlyHint = annotations?.nullableBoolean("readOnlyHint"),
            destructiveHint = annotations?.nullableBoolean("destructiveHint"),
            idempotentHint = annotations?.nullableBoolean("idempotentHint"),
            openWorldHint = annotations?.nullableBoolean("openWorldHint"),
        )
    }

    private fun request(
        method: String,
        params: JSONObject,
        protocolVersion: String,
        sessionId: String?,
        name: String? = null,
        additionalHeaders: Map<String, String> = emptyMap(),
    ): WireResponse {
        val id = requestIds.getAndIncrement()
        val decoratedParams = JSONObject(params.toString())
        if (protocolVersion == McpProtocolMode.LATEST) {
            decoratedParams.put(
                "_meta",
                (decoratedParams.optJSONObject("_meta") ?: JSONObject())
                    .put("io.modelcontextprotocol/protocolVersion", protocolVersion)
                    .put(
                        "io.modelcontextprotocol/clientInfo",
                        JSONObject().put("name", "Nexo").put("version", CLIENT_VERSION),
                    )
                    .put("io.modelcontextprotocol/clientCapabilities", McpInputRoundTrips.capabilities(elicitation != null)),
            )
        }
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", decoratedParams)
        legacySseTransport?.let { sse ->
            val maxBytes = if (method in setOf("tools/call", "resources/read")) MAX_MEDIA_RESPONSE_BYTES else MAX_RESPONSE_BYTES
            val json = try {
                sse.request(id, body, protocolVersion, singleDispatch = method == "tools/call", maxResponseBytes = maxBytes)
            } catch (failure: Exception) {
                throw safeTransportFailure(failure)
            }
            return WireResponse(json, sessionId = null)
        }
        val httpRequest = Request.Builder()
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/event-stream")
            .header(HEADER_PROTOCOL_VERSION, protocolVersion)
            .header(HEADER_METHOD, method)
            .apply {
                val requestName = if (protocolVersion == McpProtocolMode.LATEST && method == "resources/read")
                    params.getString("uri") else name
                requestName?.let {
                    header(
                        HEADER_NAME,
                        if (protocolVersion == McpProtocolMode.LATEST) {
                            encodeMcpHeaderValue(it)
                        } else {
                            it
                        },
                    )
                }
                sessionId?.let { header(HEADER_SESSION_ID, it) }
                additionalHeaders.forEach { (headerName, headerValue) ->
                    header(headerName, headerValue)
                }
            }
            .applyAuthorization()
            .build()
        val outgoing = if (method == "tools/call") httpRequest.withSingleHttpDispatch() else httpRequest
        return execute(outgoing, expectsBody = true, expectedId = id,
            maxResponseBytes = if (method in setOf("tools/call", "resources/read")) MAX_MEDIA_RESPONSE_BYTES else MAX_RESPONSE_BYTES)
    }

    private fun notification(
        method: String,
        protocolVersion: String,
        sessionId: String?,
    ) {
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", method)
            .put("params", JSONObject())
        legacySseTransport?.let { sse ->
            try {
                sse.notification(body, protocolVersion)
            } catch (failure: Exception) {
                throw safeTransportFailure(failure)
            }
            return
        }
        val httpRequest = Request.Builder()
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/event-stream")
            .header(HEADER_PROTOCOL_VERSION, protocolVersion)
            .header(HEADER_METHOD, method)
            .apply { sessionId?.let { header(HEADER_SESSION_ID, it) } }
            .applyAuthorization()
            .build()
        execute(httpRequest, expectsBody = false, expectedId = null)
    }

    private fun execute(
        request: Request,
        expectsBody: Boolean,
        expectedId: Long?,
        maxResponseBytes: Long = MAX_RESPONSE_BYTES,
    ): WireResponse {
        var currentRequest = request
        for (hop in 0..MAX_REDIRECTS) {
            val call = httpClient.newCall(currentRequest)
            synchronized(lifecycleLock) {
                check(!closed) { "MCP 客户端已关闭" }
                check(activeCall == null) { "MCP 客户端正在执行其他请求" }
                activeCall = call
            }
            try {
                var redirectLocation: String? = null
                call.execute().use { response ->
                    if (response.code in REDIRECT_STATUS_CODES && hop < MAX_REDIRECTS) {
                        redirectLocation = response.header("Location")
                        if (!redirectLocation.isNullOrBlank()) {
                            return@use
                        }
                    }
                    val sessionId = response.header(HEADER_SESSION_ID)
                    if (response.isSuccessful && !expectsBody) return WireResponse(null, sessionId)
                    val json = if (response.isSuccessful) {
                        response.readWireJson(expectedId, maxResponseBytes)
                    } else {
                        runCatching { response.readWireJson(expectedId, MAX_RESPONSE_BYTES) }.getOrNull()
                    }
                    if (!response.isSuccessful) {
                        throw McpHttpStatusException(
                            code = response.code,
                            safeMessage = if (protected) "" else response.safeErrorSummary(),
                            jsonRpcCode = json?.optJSONObject("error")?.optInt("code"),
                        )
                    }
                    if (json == null) throw IOException("MCP 响应正文为空")
                    if (expectedId != null && json.opt("id")?.toString() != expectedId.toString()) {
                        throw IOException("MCP 响应 id 不匹配")
                    }
                    json.optJSONObject("error")?.let { error ->
                        throw McpJsonRpcException(
                            code = error.optInt("code"),
                            safeMessage = if (protected) "" else error.optString("message").take(MAX_ERROR_CHARS),
                        )
                    }
                    return WireResponse(json, sessionId)
                }
                val location = redirectLocation
                if (location != null) {
                    val nextUrl = currentRequest.url.resolve(location.trim())
                        ?: throw McpHttpStatusException(302, if (protected) "" else "Invalid redirect")
                    val sameHost = nextUrl.host.equals(currentRequest.url.host, ignoreCase = true) &&
                        nextUrl.port == currentRequest.url.port
                    if (!sameHost || (protected && !nextUrl.isHttps)) {
                        throw McpHttpStatusException(302, if (protected) "" else "Cross-host redirect blocked")
                    }
                    val rebuilt = currentRequest.newBuilder().url(nextUrl).build()
                    currentRequest = if (currentRequest.tag(SingleHttpDispatch::class.java) != null) {
                        rebuilt.withSingleHttpDispatch()
                    } else rebuilt
                    continue
                }
            } catch (failure: Exception) {
                val safe = safeTransportFailure(failure)
                val dispatch = currentRequest.tag(SingleHttpDispatch::class.java)
                val uncertain = when (failure) {
                    is McpHttpStatusException -> failure.code in 500..599 || failure.code == 408
                    is McpJsonRpcException -> false
                    else -> failure is IOException
                }
                if (dispatch?.mayHaveBeenSent == true && uncertain) throw McpToolCallUnconfirmed(safe)
                throw safe
            } finally {
                synchronized(lifecycleLock) {
                    if (activeCall === call) activeCall = null
                }
            }
        }
        throw IOException("MCP 重定向次数超限")
    }

    private fun releaseLegacySession(sessionId: String, protocolVersion: String) {
        val request = Request.Builder()
            .delete()
            .header(HEADER_PROTOCOL_VERSION, protocolVersion)
            .header(HEADER_SESSION_ID, sessionId)
            .applyAuthorization()
            .build()
        httpClient.newCall(request).enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            }
        )
    }

    private fun Request.Builder.applyAuthorization(): Request.Builder = authorization.applyTo(this)

    private fun safeTransportFailure(failure: Exception): Exception = if (!protected) failure else when (failure) {
        is McpHttpStatusException, is McpJsonRpcException,
        is kotlinx.coroutines.CancellationException, is io.github.zhh_lgtm.nexo.run.RunStopSignal -> failure
        is java.net.SocketTimeoutException -> java.net.SocketTimeoutException("MCP 连接超时")
        is java.net.UnknownHostException -> java.net.UnknownHostException("MCP 域名无法解析")
        is java.net.ConnectException -> java.net.ConnectException("无法连接 MCP 服务")
        is IOException -> IOException("MCP 网络请求失败")
        else -> IllegalStateException("MCP 响应无效或请求失败")
    }

    private fun unwrapResult(response: JSONObject): JSONObject =
        response.optJSONObject("result") ?: error("MCP 响应缺少 result")

    private fun Response.readWireJson(expectedId: Long?, maxBytes: Long = MAX_RESPONSE_BYTES): JSONObject? =
        if (header("Content-Type").orEmpty().contains("text/event-stream", ignoreCase = true)) {
            readSseJson(expectedId, maxBytes)
        } else {
            readBoundedBody(maxBytes).takeIf(String::isNotBlank)?.let(::JSONObject)
        }

    private fun Response.readBoundedBody(maxBytes: Long = MAX_RESPONSE_BYTES): String {
        val bytes = body.source().use { source ->
            val buffer = Buffer()
            while (buffer.size <= maxBytes) {
                val read = source.read(
                    buffer,
                    minOf(8_192L, maxBytes + 1L - buffer.size),
                )
                if (read == -1L) break
            }
            buffer.readByteArray()
        }
        require(bytes.size <= maxBytes) { "MCP 响应超过大小限制" }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun Response.safeErrorSummary(): String =
        message.take(MAX_ERROR_CHARS).ifBlank { "HTTP $code" }

    private fun Response.readSseJson(expectedId: Long?, maxBytes: Long = MAX_RESPONSE_BYTES): JSONObject? {
        val source = body.source()
        val dataLines = mutableListOf<String>()
        var totalBytes = 0L
        var reverseCount = 0

        fun consumeEvent(): JSONObject? {
            if (dataLines.isEmpty()) return null
            val json = runCatching { JSONObject(dataLines.joinToString("\n")) }.getOrNull()
            dataLines.clear()
            if (json?.has("method") == true && json.has("id")) {
                require(++reverseCount <= 8) { "MCP_REVERSE_REQUEST_LIMIT" }
                val version = request.header(HEADER_PROTOCOL_VERSION)
                val reply = McpInputRoundTrips.reverseReply(json, elicitation, version)
                sendServerReply(reply, header(HEADER_SESSION_ID) ?: legacySessionId, version ?: McpProtocolMode.LEGACY)
                return null
            }
            return json?.takeIf { candidate ->
                expectedId == null || candidate.opt("id")?.toString() == expectedId.toString()
            }
        }

        while (true) {
            val line = source.readBoundedSseLine(maxBytes - totalBytes) ?: break
            totalBytes += line.toByteArray().size + 1L
            require(totalBytes <= maxBytes) { "MCP 响应超过大小限制" }
            when {
                line.isEmpty() -> consumeEvent()?.let { return it }
                line.startsWith(":") -> Unit
                line.startsWith("data:") -> dataLines += line.removePrefix("data:").removePrefix(" ")
            }
        }
        return consumeEvent()
    }

    /** A legacy server request is answered on the same authenticated HTTP session. */
    private fun sendServerReply(reply: JSONObject, sessionId: String?, version: String) {
        val outgoing = Request.Builder().post(reply.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json, text/event-stream").header(HEADER_PROTOCOL_VERSION, version)
            .apply { sessionId?.let { header(HEADER_SESSION_ID, it) } }.applyAuthorization().build()
        val call = httpClient.newCall(outgoing)
        synchronized(lifecycleLock) { check(!closed); reverseCalls += call }
        try { call.execute().use { check(it.isSuccessful) { "MCP_ELICITATION_REPLY_FAILED" } } }
        finally { synchronized(lifecycleLock) { reverseCalls.remove(call) } }
    }

    private fun okio.BufferedSource.readBoundedSseLine(remainingBytes: Long): String? {
        require(remainingBytes > 0L) { "MCP 响应超过大小限制" }
        val newline = indexOf('\n'.code.toByte(), 0L, remainingBytes + 1L)
        if (newline >= 0L) {
            val line = readUtf8(newline)
            skip(1L)
            return line.removeSuffix("\r")
        }
        if (request(remainingBytes + 1L)) throw IOException("MCP 响应超过大小限制")
        if (exhausted()) return null
        val tail = readUtf8().removeSuffix("\r")
        return tail.ifEmpty { null }
    }

    private fun JSONObject.nullableBoolean(key: String): Boolean? =
        if (has(key) && !isNull(key)) optBoolean(key) else null

    private fun JSONObject.nullableLong(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    private companion object {
        val toolHttpClient by lazy {
            AgentHttpClient.client.newBuilder().retryOnConnectionFailure(false)
                .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.CONNECTORS))
                .guardSingleHttpDispatch()
                .followRedirects(false).followSslRedirects(false)
                .callTimeout(10, java.util.concurrent.TimeUnit.MINUTES).readTimeout(120, java.util.concurrent.TimeUnit.SECONDS).build()
        }
        val publicCredentialHttpClient by lazy {
            toolHttpClient.newBuilder()
                .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.CONNECTORS))
                .dns(Dns { host ->
                    if (NexoNetworkProxyProvider.shouldBypassLocalDns(host, TailscaleTrafficScope.CONNECTORS)) {
                        return@Dns NexoNetworkProxyProvider.tailnetDeferredAddresses(host)
                    }
                    Dns.SYSTEM.lookup(host).also { addresses ->
                        if (addresses.isEmpty() || addresses.any { !isPublicOAuthAddress(it) }) {
                            throw UnknownHostException("MCP OAuth destination is not public")
                        }
                    }
                })
                .addNetworkInterceptor { chain ->
                    val req = chain.request()
                    val route = chain.connection()?.route()
                    val address = route?.socketAddress?.address
                    val direct = route?.proxy?.type() == Proxy.Type.DIRECT
                    val viaTailnetProxy = !direct && NexoNetworkProxyProvider.shouldBypassLocalDns(req.url.host, TailscaleTrafficScope.CONNECTORS)
                    if (!req.url.isHttps || address == null || (!viaTailnetProxy && direct && !isPublicOAuthAddress(address))) {
                        throw UnknownHostException("MCP OAuth destination is not public")
                    }
                    chain.proceed(req)
                }.build()
        }
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val CLIENT_VERSION = "1"
        const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
        const val HEADER_METHOD = "Mcp-Method"
        const val HEADER_NAME = "Mcp-Name"
        const val HEADER_SESSION_ID = "Mcp-Session-Id"
        const val MAX_RESPONSE_BYTES = 1_048_576L
        const val MAX_MEDIA_RESPONSE_BYTES = 12L * 1024 * 1024
        const val MAX_ERROR_CHARS = 200
        const val MAX_TITLE_CHARS = 160
        const val MAX_DESCRIPTION_CHARS = 2_000
        const val MAX_DISCOVERED_TOOLS = 512
        const val MAX_TOOL_LIST_PAGES = 32
        const val MAX_TOOL_CATALOG_CHARS = 1_000_000
        const val MAX_DISCOVERED_RESOURCES = 128
        const val MAX_DISCOVERED_PROMPTS = 128
        const val MAX_PROMPT_ARGUMENTS = 32
        const val MAX_URI_CHARS = 4_096
        const val MAX_MIME_CHARS = 128
        const val MAX_RESOURCE_READ_BYTES = 128 * 1024
        const val MAX_LIST_PAGES = 8
        const val MAX_REDIRECTS = 3
        val REDIRECT_STATUS_CODES = setOf(301, 302, 307, 308)
        val SUPPORTED_LEGACY_PROTOCOL_VERSIONS = setOf(
            "2024-11-05",
            "2025-03-26",
            "2025-06-18",
            McpProtocolMode.LEGACY,
        )
        val MODERN_JSON_RPC_ERRORS = setOf(-32020, -32021, -32022)
        val LEGACY_FALLBACK_HTTP_STATUSES = setOf(400, 404, 405, 415, 422, 500)
        val LEGACY_FALLBACK_JSON_RPC_ERRORS = setOf(-32600, -32601, -32602, -32000, -32002)
        val LEGACY_CATALOG_FALLBACK_JSON_RPC_ERRORS = setOf(-32600, -32602, -32000, -32002)
    }
}

class McpHttpStatusException(
    val code: Int,
    safeMessage: String,
    val jsonRpcCode: Int? = null,
) : IOException("MCP 请求失败：HTTP $code ${safeMessage.take(200)}")

class McpToolCallUnconfirmed(cause: Exception) : IOException("MCP 工具操作未取得确认回执", cause)

class McpJsonRpcException(
    val code: Int,
    safeMessage: String,
) : IOException("MCP 协议错误：code=$code ${safeMessage.take(200)}")

private class McpProtocolCompatibilityException(cause: Throwable) : IOException(cause.message, cause)

fun validateMcpEndpoint(raw: String): okhttp3.HttpUrl {
    return raw.trim().toHttpUrlOrNull() ?: error("MCP 地址无效")
}
