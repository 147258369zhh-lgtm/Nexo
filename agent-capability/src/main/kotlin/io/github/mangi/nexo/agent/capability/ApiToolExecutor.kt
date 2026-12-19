package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.McpCredentialsUnavailable
import io.github.mangi.nexo.data.repository.McpSecretStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class ApiToolExecutor(
    context: Context,
    tools: List<ApiConnectorRunTool>,
    private val baseClient: OkHttpClient = AgentHttpClient.client,
    oauthAccessTokenProvider: ((ApiConnectorDefinition, Boolean) -> String)? = null,
    secretStore: McpSecretStore,
    private val allowPrivateEndpoints: Boolean = false,
    vaultRepository: CredentialVaultRepository,
    private val recipientCurrent: () -> Boolean,
    private val forManualTest: Boolean = false,
) : CapabilityToolProvider {
    private val byModelName = tools.associateBy(ApiConnectorRunTool::modelName)
    private val appContext = context.applicationContext
    private val secrets = secretStore
    private val vault = vaultRepository
    private val oauthClient = ApiOAuth2Client(
        context = appContext,
        baseClient = baseClient,
        secretStore = secrets,
        allowPrivateEndpoints = allowPrivateEndpoints,
    )
    private val customOauthProvider = oauthAccessTokenProvider
    private val hasCustomOauthProvider = customOauthProvider != null
    private val client = ApiConnectorSsrfGuard.applyToClient(
        builder = baseClient.newBuilder().guardSingleHttpDispatch(),
        baseDns = baseClient.dns,
        allowPrivateEndpoints = allowPrivateEndpoints,
    )
        .callTimeout(90, TimeUnit.SECONDS)
        .build()
    private val http = CapabilityHttpSession(client)
    private val privateHttp = lazy {
        CapabilityHttpSession(
            ApiConnectorSsrfGuard.applyToClient(baseClient.newBuilder().guardSingleHttpDispatch(), baseClient.dns, allowPrivateEndpoints = true)
                .callTimeout(90, TimeUnit.SECONDS).build(),
        )
    }
    private val privateOauthClient = lazy {
        ApiOAuth2Client(appContext, baseClient, secrets, allowPrivateEndpoints = true)
    }
    private val privateLock = Any()

    private fun <T> privateSession(create: () -> T): T = synchronized(privateLock) {
        if (http.isClosed) throw ApiConnectorException("API_EXECUTOR_CLOSED", "该任务的外部连接已关闭")
        create()
    }

    private suspend fun resolveOauthToken(
        connector: ApiConnectorDefinition,
        forceRefresh: Boolean,
        revision: String?,
    ): String {
        customOauthProvider?.let { return it(connector, forceRefresh) }
        val client = if (allowPrivateEndpoints || !connector.allowPrivateEndpoints) oauthClient
            else privateSession { privateOauthClient.value }
        return client.accessTokenSuspend(connector, forceRefresh, revision)
    }

    override fun contains(toolName: String): Boolean = toolName in byModelName

    fun recipientCredentialRevision(connector: ApiConnectorDefinition): String? = when {
        connector.authType == ApiConnectorAuthType.OAUTH2 -> oauthClient.grantRevision(connector.id)
        ApiConnectorAuthType.isVaultBacked(connector.authType) ->
            connector.vaultEntryId?.let { vault.revision(it) }
        else -> secrets.encryptedSnapshot(apiConnectorSecretKey(connector.id))?.let { RunHostIdentity.of("api-grant", it).value }
    }

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        if (http.isClosed) return failure("API_EXECUTOR_CLOSED", "该任务的外部连接已关闭")
        val tool = byModelName[toolCall.name] ?: return failure(
            "UNKNOWN_API_TOOL",
            "API 操作未在本次运行中启用",
        )
        // Tool descriptors are frozen for one run, but disconnect is an immediate owner action.
        // Recheck durable connector state and the credential before every outbound call so a
        // model cannot continue using a stale run snapshot after the owner revoked access.
        if (!connectorStillAuthorized(tool)) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        val arguments = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }
            .getOrElse { return failure("INVALID_ARGUMENT", "API 操作参数不是 JSON object") }
        return try {
            call(tool, arguments)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ssrf: ApiConnectorSsrfException) {
            failure(ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, ssrf.message ?: "已阻止访问非公网地址")
        } catch (error: Exception) {
            if (error is RunStopSignal) throw error
            val safe = error as? ApiConnectorException
            failure(
                if (http.isClosed) "API_EXECUTOR_CLOSED" else safe?.code ?: "API_CALL_FAILED",
                if (http.isClosed) "该任务的外部连接已关闭" else safe?.message ?: "API 调用失败",
            )
        }
    }

    override fun close() {
        http.close()
        synchronized(privateLock) {
            if (privateHttp.isInitialized()) privateHttp.value.close()
            if (privateOauthClient.isInitialized()) privateOauthClient.value.close()
        }
        oauthClient.close()
    }

    private fun connectorStillAuthorized(tool: ApiConnectorRunTool): Boolean = runCatching {
        val current = ApiConnectorStore(appContext).load().firstOrNull { it.id == tool.connector.id }
            ?: return@runCatching false
        val actionOk = if (forManualTest) current.actions.any { it == tool.action }
        else current.enabled && current.activeActions.any { it == tool.action }
        actionOk && current.createdAt == tool.connector.createdAt && current.baseUrl == tool.connector.baseUrl &&
            current.authType == tool.connector.authType && current.authHeaderName == tool.connector.authHeaderName &&
            current.oauth == tool.connector.oauth && current.vaultEntryId == tool.connector.vaultEntryId &&
            current.allowPrivateEndpoints == tool.connector.allowPrivateEndpoints &&
            when {
                current.authType == ApiConnectorAuthType.NONE -> true
                current.authType == ApiConnectorAuthType.OAUTH2 -> hasCustomOauthProvider || oauthClient.credentialAvailable(current.id)
                ApiConnectorAuthType.isVaultBacked(current.authType) -> {
                    val vid = current.vaultEntryId?.takeIf(String::isNotBlank) ?: return@runCatching false
                    vault.matchesUrl(vid, current.baseUrl)
                }
                else -> !secrets.bearerToken(apiConnectorSecretKey(current.id)).isNullOrBlank()
            }
    }.getOrDefault(false)

    private suspend fun call(
        tool: ApiConnectorRunTool,
        arguments: JSONObject,
    ): AgentToolProtocol.ToolResult {
        val action = tool.action
        val schema = JSONObject(action.inputSchemaJson)
        val allowedProperties = schema.optJSONObject("properties")
            ?.keys()
            ?.asSequence()
            ?.toSet()
            .orEmpty()
        val required = schema.optJSONArray("required").stringSet()
        val unexpected = arguments.keys().asSequence().filterNot { it in allowedProperties }.toList()
        if (unexpected.isNotEmpty()) {
            return failure("INVALID_ARGUMENT", "包含未声明的参数：${unexpected.joinToString()}")
        }
        val missing = required.filter { !arguments.has(it) || arguments.opt(it) == JSONObject.NULL }
        if (missing.isNotEmpty()) {
            return failure("MISSING_ARGUMENT", "缺少必填参数：${missing.joinToString()}")
        }
        var path = action.path
        action.pathParameters.forEach { name ->
            val value = argumentText(arguments.opt(name))
                ?: throw ApiConnectorException("MISSING_ARGUMENT", "路径参数 $name 缺失")
            path = path.replace("{$name}", encodePathSegment(value))
        }
        if (PATH_PARAMETER.containsMatchIn(path)) {
            throw ApiConnectorException("INVALID_PATH", "API 路径仍有未替换参数")
        }
        val effectivePrivate = allowPrivateEndpoints || tool.connector.allowPrivateEndpoints
        val activeHttp = if (effectivePrivate && !allowPrivateEndpoints) {
            privateSession { privateHttp.value }
        } else {
            http
        }
        val fullUrl = tool.connector.baseUrl.trimEnd('/') + "/" + path.trimStart('/')
        val url = ApiConnectorSsrfGuard.validateUrl(
            raw = fullUrl,
            requireHttps = true,
            allowPrivateEndpoints = effectivePrivate,
        )
        if (!url.host.equals(tool.connector.baseUrl.toHttpUrlOrNull()?.host, ignoreCase = true)) {
            throw ApiConnectorException("HOST_CHANGED", "API 请求不能切换到其他主机")
        }
        val builder = url.newBuilder()
        action.queryParameters.forEach { name ->
            argumentText(arguments.opt(name))?.let { builder.addQueryParameter(name, it) }
        }
        val isFormBody = action.contentType.equals("application/x-www-form-urlencoded", ignoreCase = true)
        val requestBody = JSONObject()
        val formBuilder = if (isFormBody) FormBody.Builder() else null
        action.bodyParameters.forEach { name ->
            if (arguments.has(name) && arguments.opt(name) != JSONObject.NULL) {
                if (isFormBody) {
                    argumentText(arguments.opt(name))?.let { formBuilder?.add(name, it) }
                } else {
                    requestBody.put(name, arguments.opt(name))
                }
            }
        }
        val builtForm = formBuilder?.build()
        val bodyJson = if (!isFormBody && action.bodyParameters.isNotEmpty()) requestBody.toString() else ""
        val hasBodyContent = if (isFormBody) (builtForm?.size ?: 0) > 0 else requestBody.length() > 0
        if (action.requestBodyRequired && action.bodyParameters.isNotEmpty() && !hasBodyContent) {
            return failure("MISSING_ARGUMENT", "该 API 操作需要请求体参数")
        }
        // Pin this request and its 401 retry to one grant, even outside the Agent run scope.
        val bound = tool.connector.authType != ApiConnectorAuthType.NONE &&
            !(tool.connector.authType == ApiConnectorAuthType.OAUTH2 && hasCustomOauthProvider)
        val revision = if (bound) {
            recipientCredentialRevision(tool.connector)
                ?: return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        } else null
        fun stillAuthorized(): Boolean = connectorStillAuthorized(tool) &&
            (revision == null || recipientCredentialRevision(tool.connector) == revision)
        val oauthBearer = if (tool.connector.authType == ApiConnectorAuthType.OAUTH2) {
            resolveOauthToken(tool.connector, false, revision)
        } else null
        val vaultHeaders = if (ApiConnectorAuthType.isVaultBacked(tool.connector.authType)) {
            val resolved = vault.resolveRequestHeadersForUrl(
                url.toString(), entryId = tool.connector.vaultEntryId, expectedRevision = revision,
            )
            if (resolved.isEmpty()) {
                throw ApiConnectorException("VAULT_CREDENTIAL_MISSING", "未找到匹配当前域名的已保存凭证，请重新登录或绑定")
            }
            resolved
        } else emptyMap()
        val request = Request.Builder()
            .url(builder.build())
            .header("Accept", "application/json, text/plain;q=0.8")
            .header("User-Agent", "Nexo-Capability-Center/1")
            .apply {
                action.headerParameters.forEach { name ->
                    argumentText(arguments.opt(name))?.let { header(name, it) }
                }
                when {
                    tool.connector.authType == ApiConnectorAuthType.NONE -> Unit
                    tool.connector.authType == ApiConnectorAuthType.BEARER -> header(
                        "Authorization",
                        "Bearer " + credential(tool.connector),
                    )
                    tool.connector.authType == ApiConnectorAuthType.HEADER -> header(
                        tool.connector.authHeaderName,
                        credential(tool.connector),
                    )
                    tool.connector.authType == ApiConnectorAuthType.OAUTH2 -> header(
                        "Authorization",
                        "Bearer " + checkNotNull(oauthBearer),
                    )
                    ApiConnectorAuthType.isVaultBacked(tool.connector.authType) -> {
                        vaultHeaders.forEach { (k, v) -> header(k, v) }
                    }
                }
                val media = "application/json; charset=utf-8".toMediaType()
                val reqBody = if (isFormBody) builtForm ?: FormBody.Builder().build() else bodyJson.toRequestBody(media)
                when (action.method) {
                    ApiHttpMethod.GET -> Unit
                    ApiHttpMethod.DELETE -> method("DELETE", if (hasBodyContent) reqBody else null)
                    ApiHttpMethod.POST -> method("POST", reqBody)
                    ApiHttpMethod.PUT -> method("PUT", reqBody)
                    ApiHttpMethod.PATCH -> method("PATCH", reqBody)
                    else -> throw ApiConnectorException("UNSUPPORTED_METHOD", "不支持的 HTTP 方法")
                }
            }
            .build()
        if (!stillAuthorized()) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        if (!recipientCurrent()) {
            return failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "连接或授权已变化，本次未发送数据")
        }
        if (!action.isReadOnly) return executeMutation(tool, request, activeHttp, effectivePrivate)
        val firstOutcome = activeHttp.executeSuspending(request) { response ->
            if (response.code == 401 && tool.connector.authType == ApiConnectorAuthType.OAUTH2) {
                null
            } else {
                responseResult(tool, action, response, effectivePrivate)
            }
        }
        if (firstOutcome != null) return firstOutcome
        if (!stillAuthorized()) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        val retried = request.newBuilder()
            .header("Authorization", "Bearer " + resolveOauthToken(tool.connector, true, revision))
            .build()
        if (!stillAuthorized()) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        if (!recipientCurrent()) {
            return failure("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", "连接或授权已变化，本次未重发数据")
        }
        return activeHttp.executeSuspending(retried) { retryResponse ->
            responseResult(tool, action, retryResponse, effectivePrivate)
        }
    }

    private suspend fun executeMutation(
        tool: ApiConnectorRunTool,
        request: Request,
        activeHttp: CapabilityHttpSession,
        effectivePrivate: Boolean,
    ): AgentToolProtocol.ToolResult {
        val dispatch = SingleHttpDispatch()
        return try {
            activeHttp.executeSuspending(request.withSingleHttpDispatch(dispatch)) { response ->
                if (response.code in 500..599 || response.code == 408 ||
                    response.code == 401 && tool.connector.authType == ApiConnectorAuthType.OAUTH2) {
                    unknownMutationOutcome(response.code)
                } else responseResult(tool, tool.action, response, effectivePrivate)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ssrf: ApiConnectorSsrfException) {
            throw ApiConnectorException(ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, ssrf.message ?: "已阻止访问非公网地址", ssrf)
        } catch (failure: IOException) {
            if (dispatch.mayHaveBeenSent) unknownMutationOutcome() else throw failure
        } catch (failure: ApiConnectorException) {
            if (dispatch.mayHaveBeenSent) unknownMutationOutcome() else throw failure
        }
    }

    private fun unknownMutationOutcome(status: Int? = null) = AgentToolProtocol.ToolResult(
        JSONObject().put("ok", false).put("code", "ACTION_OUTCOME_UNKNOWN")
            .put("outcome_unknown", true).put("http_status", status)
            .put("message", "API 操作结果未确认。请先查询远端状态，避免重复执行。").toString(),
        sensitive = true,
    )

    private fun responseResult(
        tool: ApiConnectorRunTool,
        action: ApiConnectorAction,
        response: okhttp3.Response,
        effectivePrivate: Boolean = allowPrivateEndpoints,
    ): AgentToolProtocol.ToolResult {
        if (response.isRedirect) {
            ApiConnectorSsrfGuard.validateRedirectTarget(
                currentUrl = response.request.url,
                locationHeader = response.header("Location"),
                requireHttps = true,
                allowPrivateEndpoints = effectivePrivate,
            )
            return failure("API_REDIRECT", "API 返回重定向，为避免凭据泄漏已拒绝")
        }
        val body = readResponseBody(response)
        val mime = response.body.contentType()?.let { "${it.type}/${it.subtype}" }.orEmpty()
        val disposition = response.header("Content-Disposition").orEmpty().take(1024)
        val fileResponse = response.isSuccessful && body.bytes.isNotEmpty() && (disposition.startsWith("attachment", true) ||
            mime.isNotBlank() && !mime.startsWith("text/") && !mime.endsWith("json") && !mime.endsWith("xml") &&
                !mime.endsWith("javascript") && !mime.endsWith("x-www-form-urlencoded"))
        val payload = JSONObject()
            .put("ok", response.isSuccessful)
            .put("connector", tool.connector.name)
            .put("operation", action.name)
            .put("method", action.method)
            .put("http_status", response.code)
        val parsed = if (fileResponse) null else runCatching { JSONObject(body.text) }.getOrNull()
            ?: runCatching { JSONArray(body.text) }.getOrNull()
        val attachment = if (fileResponse) {
            val fileName = Regex("filename\\s*=\\s*(?:\"([^\"]*)\"|([^;]+))", RegexOption.IGNORE_CASE).find(disposition)
                ?.let { it.groupValues[1].ifBlank { it.groupValues[2].trim() } }
                ?: "response." + (android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin")
            payload.put("content", "API 返回了文件").put("media_type", mime).put("size_bytes", body.bytes.size)
            listOf(AgentToolProtocol.ToolFile(fileName, mime.ifBlank { "application/octet-stream" }, body.bytes))
        } else {
            if (parsed != null) payload.put("content", parsed) else payload.put("content", body.text)
            emptyList()
        }
        if (!response.isSuccessful) payload.put("code", "API_HTTP_ERROR")
        return AgentToolProtocol.ToolResult(content = payload.toString(), sensitive = true, files = attachment)
    }

    private fun credential(connector: ApiConnectorDefinition): String = try {
        secrets.bearerToken(apiConnectorSecretKey(connector.id))
            ?: throw ApiConnectorException("CREDENTIAL_MISSING", "该 API 连接尚未配置访问令牌")
    } catch (_: McpCredentialsUnavailable) {
        throw ApiConnectorException("CREDENTIAL_UNAVAILABLE", "API 凭据不可用，请重新填写")
    }

    private fun readResponseBody(response: okhttp3.Response): ResponseBody {
        val declared = response.body.contentLength()
        if (declared > MAX_RESPONSE_BYTES) {
            throw ApiConnectorException("RESPONSE_TOO_LARGE", "API 响应超过 1 MiB 上限")
        }
        val output = ByteArrayOutputStream()
        var total = 0
        response.body.byteStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_RESPONSE_BYTES) {
                    throw ApiConnectorException("RESPONSE_TOO_LARGE", "API 响应超过 1 MiB 上限")
                }
                output.write(buffer, 0, count)
            }
        }
        val charset = response.body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val bytes = output.toByteArray()
        return ResponseBody(text = bytes.toString(charset), bytes = bytes)
    }

    private fun failure(code: String, message: String): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", code).put("message", message).toString(), sensitive = true)

    private fun argumentText(value: Any?): String? = when (value) {
        null, JSONObject.NULL -> null
        is String -> value
        is Number, is Boolean -> value.toString()
        is JSONArray -> buildList {
            for (index in 0 until value.length()) {
                value.opt(index)?.let { item ->
                    if (item !is JSONObject && item !is JSONArray && item != JSONObject.NULL) add(item.toString())
                }
            }
        }.joinToString(",")
        else -> null
    }?.also {
        if ('\r' in it || '\n' in it || it.length > MAX_ARGUMENT_LENGTH) {
            throw ApiConnectorException("INVALID_ARGUMENT", "API 参数包含不允许的内容")
        }
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private data class ResponseBody(val text: String, val bytes: ByteArray)

    private fun JSONArray?.stringSet(): Set<String> = if (this == null) emptySet() else buildSet {
        for (index in 0 until length()) optString(index).takeIf(String::isNotBlank)?.let(::add)
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val MAX_ARGUMENT_LENGTH = 8_192
        val PATH_PARAMETER = Regex("\\{[A-Za-z_][A-Za-z0-9_-]{0,63}\\}")
    }
}
