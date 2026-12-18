package io.github.mangi.nexo.agent.capability

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunPauseException
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.McpCredentialsUnavailable
import io.github.mangi.nexo.data.repository.McpSecretStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class ApiConnectorService(
    context: Context,
    private val baseClient: OkHttpClient = AgentHttpClient.client,
    connectorStore: ApiConnectorStore? = null,
    secretStore: McpSecretStore? = null,
    private val allowPrivateEndpoints: Boolean = false,
    vaultRepository: CredentialVaultRepository? = null,
) {
    private val appContext = context.applicationContext
    private val store = connectorStore ?: ApiConnectorStore(appContext)
    private val secrets = secretStore ?: McpSecretStore(appContext)
    private val vault = vaultRepository ?: CredentialVaultRepository(appContext)
    private val oauthClient = ApiOAuth2Client(
        context = appContext,
        baseClient = baseClient,
        secretStore = secrets,
        allowPrivateEndpoints = allowPrivateEndpoints,
    )
    private val httpClient = buildHttpClient(allowPrivateEndpoints)

    private fun buildHttpClient(allowPrivate: Boolean): OkHttpClient = ApiConnectorSsrfGuard.applyToClient(
        builder = baseClient.newBuilder(),
        baseDns = baseClient.dns,
        allowPrivateEndpoints = allowPrivate,
    )
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    fun connectors(): List<ApiConnectorDefinition> = store.load()

    suspend fun importOpenApi(
        requestedName: String,
        specUrl: String,
        authType: String,
        authHeaderName: String,
        credential: String,
        oauth: ApiOAuth2Configuration? = null,
        oauthClientSecret: String = "",
        vaultEntryId: String? = null,
        allowPrivate: Boolean = allowPrivateEndpoints,
    ): ApiConnectorImportResult = withContext(Dispatchers.IO) {
        val effectivePrivate = allowPrivateEndpoints || allowPrivate
        val sourceUrl = validateSpecUrl(specUrl, effectivePrivate)
        val text = fetchSpecification(sourceUrl, effectivePrivate)
        val id = "api-" + UUID.randomUUID().toString().lowercase(Locale.ROOT)
        val imported = OpenApiConnectorParser.parse(text, sourceUrl, requestedName, id, authType, authHeaderName, effectivePrivate, vaultEntryId)
        persistNewConnector(imported.connector, credential, oauth, oauthClientSecret)
        imported
    }

    suspend fun importOpenApiContent(
        requestedName: String,
        specification: String,
        authType: String,
        authHeaderName: String,
        credential: String,
        oauth: ApiOAuth2Configuration? = null,
        oauthClientSecret: String = "",
        vaultEntryId: String? = null,
        allowPrivate: Boolean = allowPrivateEndpoints,
    ): ApiConnectorImportResult = withContext(Dispatchers.IO) {
        val effectivePrivate = allowPrivateEndpoints || allowPrivate
        val id = "api-" + UUID.randomUUID().toString().lowercase(Locale.ROOT)
        val imported = OpenApiConnectorParser.parse(specification, "", requestedName, id, authType, authHeaderName, effectivePrivate, vaultEntryId)
        persistNewConnector(imported.connector, credential, oauth, oauthClientSecret)
        imported
    }

    suspend fun createManualConnector(
        name: String,
        baseUrl: String,
        method: String,
        path: String,
        actionName: String = "",
        description: String = "",
        queryParameters: List<String> = emptyList(),
        bodyParameters: List<String> = emptyList(),
        contentType: String = "application/json",
        authType: String = ApiConnectorAuthType.NONE,
        authHeaderName: String = "X-API-Key",
        credential: String = "",
        oauth: ApiOAuth2Configuration? = null,
        oauthClientSecret: String = "",
        vaultEntryId: String? = null,
        allowPrivate: Boolean = allowPrivateEndpoints,
    ): ApiConnectorDefinition = withContext(Dispatchers.IO) {
        val effectivePrivate = allowPrivateEndpoints || allowPrivate
        val id = "api-" + UUID.randomUUID().toString().lowercase(Locale.ROOT)
        val definition = OpenApiConnectorParser.createManualSingleEndpoint(
            id, name, baseUrl, method, path, actionName, description,
            queryParameters, bodyParameters, contentType, authType, authHeaderName, vaultEntryId, effectivePrivate,
        )
        persistNewConnector(definition, credential, oauth, oauthClientSecret)
        store.load().first { it.id == id }
    }

    suspend fun reimportOpenApi(connectorId: String): ApiConnectorImportResult = withContext(Dispatchers.IO) {
        val existing = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        val rawSource = existing.sourceUrl?.takeIf(String::isNotBlank)
            ?: throw ApiConnectorException("SOURCE_URL_MISSING", "该连接并非从远程 OpenAPI 地址导入，请使用编辑配置")
        val effectivePrivate = allowPrivateEndpoints || existing.allowPrivateEndpoints
        val sourceUrl = validateSpecUrl(rawSource, effectivePrivate)
        val text = fetchSpecification(sourceUrl, effectivePrivate)
        val parsed = OpenApiConnectorParser.parse(
            text, sourceUrl, existing.name, existing.id, existing.authType, existing.authHeaderName, effectivePrivate, existing.vaultEntryId,
        )
        val enabledByName = existing.actions.associate { it.name to it.enabled }
        val updated = existing.copy(
            description = parsed.connector.description.ifBlank { existing.description },
            baseUrl = parsed.connector.baseUrl,
            actions = parsed.connector.actions.map { it.copy(enabled = enabledByName[it.name] == true) },
            updatedAt = System.currentTimeMillis(),
        )
        synchronized(MUTATION_LOCK) { store.upsert(updated) }
        ApiConnectorImportResult(updated, parsed.skippedOperations)
    }

    fun updateConnectorConfig(
        connectorId: String,
        name: String,
        authType: String,
        authHeaderName: String,
        credential: String = "",
        vaultEntryId: String? = null,
        allowPrivate: Boolean = false,
    ): List<ApiConnectorDefinition> = synchronized(MUTATION_LOCK) {
        val existing = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        val next = existing.copy(
            name = name.trim().ifBlank { existing.name },
            authType = authType,
            authHeaderName = authHeaderName.trim().ifBlank { existing.authHeaderName },
            oauth = if (authType == ApiConnectorAuthType.OAUTH2) existing.oauth else null,
            vaultEntryId = if (ApiConnectorAuthType.isVaultBacked(authType)) vaultEntryId?.trim()?.takeIf(String::isNotBlank) else null,
            allowPrivateEndpoints = allowPrivate,
            updatedAt = System.currentTimeMillis(),
        )
        if (ApiConnectorAuthType.isVaultBacked(next.authType) && next.vaultEntryId.isNullOrBlank()) {
            throw ApiConnectorException("VAULT_ENTRY_MISSING", "请选择或登录获取网页凭证")
        }
        val previousConnectors = store.load()
        val key = apiConnectorSecretKey(connectorId)
        val previousSecret = secrets.encryptedSnapshot(key)
        try {
            when {
                next.authType == ApiConnectorAuthType.OAUTH2 -> Unit
                next.authType == ApiConnectorAuthType.NONE || ApiConnectorAuthType.isVaultBacked(next.authType) -> secrets.clear(key)
                credential.isNotBlank() -> secrets.setBearerToken(key, credential)
            }
            store.upsert(next)
        } catch (failure: Throwable) {
            runCatching { secrets.restoreEncryptedSnapshot(key, previousSecret) }
            runCatching { store.save(previousConnectors) }
            throw failure
        }
    }

    suspend fun testAction(connectorId: String, actionName: String, argumentsJson: String = "{}"): AgentToolProtocol.ToolResult {
        val connector = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        val action = connector.actions.firstOrNull { it.name == actionName }
            ?: throw ApiConnectorException("ACTION_NOT_FOUND", "API 操作不存在")
        val testToolName = "test_${connector.id}_${action.name}"
        val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool(testToolName, connector, action)))
        return ApiToolExecutor(
            appContext, snapshot, baseClient, secretStore = secrets,
            allowPrivateEndpoints = allowPrivateEndpoints || connector.allowPrivateEndpoints,
            vaultRepository = vault, forManualTest = true,
        ).use { it.execute(AgentToolProtocol.ToolCall("manual-test", testToolName, argumentsJson)) }
    }

    private fun persistNewConnector(
        connector: ApiConnectorDefinition,
        credential: String,
        oauth: ApiOAuth2Configuration?,
        oauthClientSecret: String,
    ) = synchronized(MUTATION_LOCK) {
        val connectorId = connector.id
        val previousConnectors = store.load()
        val previousSecret = secrets.encryptedSnapshot(apiConnectorSecretKey(connectorId))
        try {
            when {
                connector.authType == ApiConnectorAuthType.OAUTH2 -> {
                    val configuration = oauth
                        ?: throw ApiConnectorException("OAUTH_CONFIG_MISSING", "OAuth 授权配置缺失")
                    if (configuration.usesClientSecret && oauthClientSecret.isBlank()) {
                        throw ApiConnectorException("OAUTH_CLIENT_SECRET_MISSING", "请填写 OAuth Client Secret")
                    }
                    val normalized = store.validate(connector.copy(oauth = configuration))
                    store.upsert(normalized)
                    oauthClient.setClientSecret(connectorId, oauthClientSecret)
                }
                ApiConnectorAuthType.isVaultBacked(connector.authType) -> {
                    val vaultId = connector.vaultEntryId?.takeIf(String::isNotBlank)
                        ?: throw ApiConnectorException("VAULT_ENTRY_MISSING", "请先选择或通过网页登录获取凭证")
                    if (!vault.matchesUrl(vaultId, connector.baseUrl)) {
                        throw ApiConnectorException("VAULT_HOST_MISMATCH", "所选凭证域名与当前 API 主机不匹配")
                    }
                    secrets.clear(apiConnectorSecretKey(connectorId))
                    store.upsert(connector)
                }
                else -> {
                    updateCredential(connector, credential, previousSecret)
                    store.upsert(connector)
                }
            }
        } catch (failure: Throwable) {
            runCatching { secrets.restoreEncryptedSnapshot(apiConnectorSecretKey(connectorId), previousSecret) }
            runCatching { store.save(previousConnectors) }
            throw failure
        }
    }

    fun setEnabled(connectorId: String, enabled: Boolean): List<ApiConnectorDefinition> = synchronized(MUTATION_LOCK) {
        val current = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        store.upsert(current.copy(enabled = enabled, updatedAt = System.currentTimeMillis()))
    }

    fun setActionEnabled(
        connectorId: String,
        actionName: String,
        enabled: Boolean,
    ): List<ApiConnectorDefinition> = synchronized(MUTATION_LOCK) {
        val current = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        var matched = false
        val actions = current.actions.map { action ->
            if (action.name == actionName) {
                matched = true
                action.copy(enabled = enabled)
            } else {
                action
            }
        }
        if (!matched) throw ApiConnectorException("ACTION_NOT_FOUND", "API 操作不存在")
        store.upsert(
            current.copy(actions = actions, updatedAt = System.currentTimeMillis()),
        )
    }

    fun delete(connectorId: String): List<ApiConnectorDefinition> {
        if (store.load().none { it.id == connectorId }) {
            throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        }
        return deleteMany(listOf(connectorId))
    }

    /**
     * Removes metadata and encrypted credentials as one best-effort operation.
     * Missing ids are already removed, so plugin cleanup can be retried safely.
     */
    fun deleteMany(connectorIds: Collection<String>): List<ApiConnectorDefinition> = synchronized(MUTATION_LOCK) {
        val ids = connectorIds.map(String::trim).filter(String::isNotBlank).toSet()
        if (ids.isEmpty()) return@synchronized store.load()
        val current = store.load()
        val existing = current.filter { it.id in ids }
        val snapshots = existing.associate { connector ->
            val key = apiConnectorSecretKey(connector.id)
            key to secrets.encryptedSnapshot(key)
        }
        try {
            existing.forEach { connector ->
                if (connector.authType == ApiConnectorAuthType.OAUTH2) {
                    oauthClient.clear(connector.id)
                } else {
                    secrets.clear(apiConnectorSecretKey(connector.id))
                }
            }
            store.save(current.filterNot { it.id in ids })
        } catch (failure: Throwable) {
            snapshots.forEach { (key, snapshot) ->
                runCatching { secrets.restoreEncryptedSnapshot(key, snapshot) }
            }
            throw failure
        }
    }

    /** Removes local credentials while keeping the connector and its reviewed tool boundary. */
    fun disconnect(connectorId: String): List<ApiConnectorDefinition> = synchronized(MUTATION_LOCK) {
        val connector = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        when {
            connector.authType == ApiConnectorAuthType.NONE -> store.load()
            connector.authType == ApiConnectorAuthType.OAUTH2 -> {
                oauthClient.clear(connector.id)
                store.load()
            }
            ApiConnectorAuthType.isVaultBacked(connector.authType) -> {
                store.upsert(connector.copy(vaultEntryId = null, updatedAt = System.currentTimeMillis()))
            }
            else -> {
                val key = apiConnectorSecretKey(connector.id)
                val previous = secrets.encryptedSnapshot(key)
                try {
                    secrets.clear(key)
                } catch (failure: Throwable) {
                    runCatching { secrets.restoreEncryptedSnapshot(key, previous) }
                    throw failure
                }
                store.load()
            }
        }
    }

    fun credentialAvailable(connector: ApiConnectorDefinition): Boolean = when {
        connector.authType == ApiConnectorAuthType.NONE -> true
        connector.authType == ApiConnectorAuthType.OAUTH2 -> runCatching {
            oauthClient.credentialAvailable(connector.id)
        }.getOrDefault(false)
        ApiConnectorAuthType.isVaultBacked(connector.authType) -> runCatching {
            val vid = connector.vaultEntryId?.takeIf(String::isNotBlank) ?: return@runCatching false
            vault.matchesUrl(vid, connector.baseUrl)
        }.getOrDefault(false)
        else -> runCatching {
            !secrets.bearerToken(apiConnectorSecretKey(connector.id)).isNullOrBlank()
        }.getOrDefault(false)
    }

    fun beginAuthorization(connectorId: String): ApiOAuthAuthorizationRequest =
        oauthClient.beginAuthorization(connectorId)

    fun completeAuthorization(callback: Uri?): ApiOAuthCallbackResult =
        oauthClient.completeAuthorization(callback)

    fun updateCredential(
        connector: ApiConnectorDefinition,
        credential: String,
    ) {
        if (connector.authType == ApiConnectorAuthType.OAUTH2) {
            throw ApiConnectorException("OAUTH_AUTHORIZATION_REQUIRED", "OAuth 连接请使用重新授权")
        }
        synchronized(MUTATION_LOCK) {
            val key = apiConnectorSecretKey(connector.id)
            val previousSecret = secrets.encryptedSnapshot(key)
            try {
                updateCredential(connector, credential, previousSecret)
            } catch (failure: Throwable) {
                runCatching { secrets.restoreEncryptedSnapshot(key, previousSecret) }
                throw failure
            }
        }
    }

    private fun updateCredential(
        connector: ApiConnectorDefinition,
        credential: String,
        previousSecret: String?,
    ) {
        val key = apiConnectorSecretKey(connector.id)
        require(connector.authType != ApiConnectorAuthType.OAUTH2) {
            "OAuth 连接不能直接写入访问令牌"
        }
        if (connector.authType == ApiConnectorAuthType.NONE) {
            secrets.clear(key)
        } else {
            require(credential.isNotBlank()) { "该连接需要填写访问令牌" }
            secrets.setBearerToken(key, credential)
        }
    }

    private suspend fun fetchSpecification(url: String, allowPrivate: Boolean): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, application/yaml, text/yaml, application/vnd.oai.openapi+json")
            .header("User-Agent", "Nexo-Capability-Center/1")
            .build()
        val activeClient = if (allowPrivate == allowPrivateEndpoints) httpClient else buildHttpClient(allowPrivate)
        return CapabilityHttpSession(activeClient).use { session ->
            try {
                session.executeSuspending(request) { response ->
                    if (response.isRedirect) {
                        ApiConnectorSsrfGuard.validateRedirectTarget(
                            currentUrl = request.url,
                            locationHeader = response.header("Location"),
                            requireHttps = true,
                            allowPrivateEndpoints = allowPrivate,
                        )
                        throw ApiConnectorException("SPEC_REDIRECT", "OpenAPI 文档地址发生重定向，已拒绝")
                    }
                    if (!response.isSuccessful) {
                        throw ApiConnectorException(
                            "SPEC_HTTP_ERROR",
                            "OpenAPI 文档读取失败（HTTP ${response.code}）",
                        )
                    }
                    if (response.body.contentLength() > MAX_SPEC_BYTES) {
                        throw ApiConnectorException("SPEC_TOO_LARGE", "OpenAPI 文档超过 2 MiB 上限")
                    }
                    val cache = ByteArrayOutputStream()
                    response.body.byteStream().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_SPEC_BYTES) {
                                throw ApiConnectorException("SPEC_TOO_LARGE", "OpenAPI 文档超过 2 MiB 上限")
                            }
                            cache.write(buffer, 0, count)
                        }
                    }
                    cache.toByteArray().toString(Charsets.UTF_8)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ssrf: ApiConnectorSsrfException) {
                throw ApiConnectorException(
                    ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED,
                    ssrf.message ?: "OpenAPI 文档地址被安全策略拦截",
                    ssrf,
                )
            }
        }
    }

    private fun validateSpecUrl(raw: String, allowPrivate: Boolean): String {
        val uri = runCatching { URI(raw.trim()) }
            .getOrElse { throw ApiConnectorException("INVALID_SPEC_URL", "OpenAPI 文档地址无效") }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && !(allowPrivate && scheme == "http")) {
            val code = if (scheme != "http" && scheme != "https") ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED else "INVALID_SPEC_URL"
            throw ApiConnectorException(code, "OpenAPI 文档必须使用 HTTPS")
        }
        if (uri.host.isNullOrBlank()) {
            throw ApiConnectorException("INVALID_SPEC_URL", "OpenAPI 文档地址无效")
        }
        val portOk = uri.port in setOf(-1, 443) || (allowPrivate && uri.port in 1..65535)
        if (uri.rawUserInfo != null || !portOk) {
            throw ApiConnectorException("INVALID_SPEC_URL", "OpenAPI 文档地址包含不允许的凭据或端口")
        }
        ApiConnectorSsrfGuard.validateUrl(
            raw = uri.toASCIIString(),
            requireHttps = true,
            allowPrivateEndpoints = allowPrivate,
        )
        return uri.toASCIIString()
    }

    internal companion object {
        val MUTATION_LOCK = Any()
        const val MAX_SPEC_BYTES = 2 * 1024 * 1024
    }
}

internal data class ApiConnectorRunTool(
    val modelName: String,
    val connector: ApiConnectorDefinition,
    val action: ApiConnectorAction,
)

internal class ApiConnectorSnapshot(
    val tools: List<ApiConnectorRunTool>,
) {
    private val byModelName = tools.associateBy(ApiConnectorRunTool::modelName)

    fun resolve(modelName: String): ApiConnectorRunTool? = byModelName[modelName]

    fun bindings(context: Context, allowPrivateEndpoints: Boolean = false): List<RunHostBinding> = tools.groupBy { it.connector.id }.map { (id, rows) ->
        val snapshot = ApiConnectorSnapshot(rows)
        val schemas = JSONArray().also(snapshot::appendModelTools)
        val descriptors = rows.map { tool ->
            val effect = if (tool.action.isReadOnly) io.github.zhh_lgtm.nexo.kernel.api.EffectClass.READ
                else io.github.zhh_lgtm.nexo.kernel.api.EffectClass.HIGH_RISK
            io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor(tool.modelName, "api", "${tool.connector.name}: ${tool.action.description}".take(180),
                tool.action.description.ifBlank { "API ${tool.action.name}" }, "nexo-api://${tool.modelName}/input", effectClass = effect,
                replayPolicy = NexoToolEffectClassifier.replayPolicy(effect), timeoutMs = 90_000,
                hostKind = io.github.zhh_lgtm.nexo.kernel.api.HostKind.CONNECTOR)
        }
        val executor = ApiToolExecutor(context, snapshot, allowPrivateEndpoints = allowPrivateEndpoints || rows.first().connector.allowPrivateEndpoints)
        RunHostBinding(RunHostIdentity.of("api", id), descriptors, schemas, executor, available = { name ->
            val frozen = snapshot.resolve(name)!!
            val current = ApiConnectorStore(context).load().firstOrNull { it.id == id }
            current != null && current.enabled && current.createdAt == frozen.connector.createdAt &&
                current.baseUrl == frozen.connector.baseUrl &&
                current.authType == frozen.connector.authType && current.authHeaderName == frozen.connector.authHeaderName &&
                current.oauth == frozen.connector.oauth && current.vaultEntryId == frozen.connector.vaultEntryId &&
                current.allowPrivateEndpoints == frozen.connector.allowPrivateEndpoints &&
                current.activeActions.any { it == frozen.action }
        }, displayName = rows.first().connector.name, recipient = recipient@ { name ->
            val tool = snapshot.resolve(name) ?: return@recipient null
            val connector = tool.connector
            val credential = if (connector.authType == ApiConnectorAuthType.NONE) null else {
                executor.recipientCredentialRevision(connector) ?: return@recipient null
            }
            JSONArray(listOf(connector.createdAt, connector.baseUrl, connector.authType, connector.authHeaderName,
                connector.oauth?.toString(), connector.vaultEntryId, tool.action.method, tool.action.path, credential)).toString()
        })
    }

    fun appendModelTools(destination: JSONArray) {
        tools.forEach { tool ->
            val risk = if (tool.action.destructive) "可能修改外部数据。" else ""
            val description = buildString {
                append("REST API 连接「").append(tool.connector.name).append("」提供的操作。")
                if (tool.action.description.isNotBlank()) append(tool.action.description).append('。')
                append(risk)
            }.take(1_200)
            destination.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.modelName)
                            .put("description", description)
                            .put("parameters", JSONObject(tool.action.inputSchemaJson)),
                    ),
            )
        }
    }

    companion object {
        val EMPTY = ApiConnectorSnapshot(emptyList())

        fun load(context: Context): ApiConnectorSnapshot {
            val runners = mutableListOf<ApiConnectorRunTool>()
            val service = ApiConnectorService(context)
            try {
                service.connectors()
                    .filter { it.enabled && service.credentialAvailable(it) }
                    .forEach { connector ->
                        connector.activeActions.forEach { action ->
                            if (runners.size >= MAX_RUN_TOOLS) return@forEach
                            runners += ApiConnectorRunTool(
                                modelName = modelToolName(connector.id, action.name),
                                connector = connector,
                                action = action,
                            )
                        }
                    }
            } catch (failure: ApiConnectorException) {
                if (failure.code != "CONNECTOR_CONFIG_CORRUPT") throw failure
                return EMPTY
            }
            return ApiConnectorSnapshot(runners)
        }

        internal fun modelToolName(connectorId: String, actionName: String): String {
            val connectorPart = connectorId.filter(Char::isLetterOrDigit).takeLast(6).ifBlank { "api" }
            val normalized = actionName
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(30)
                .ifBlank { "call" }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$connectorId\u0000$actionName".toByteArray())
                .take(4)
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            return "api_${connectorPart}_${normalized}_$digest"
        }

        private const val MAX_RUN_TOOLS = 64
    }
}

internal class ApiToolExecutor(
    context: Context,
    private val snapshot: ApiConnectorSnapshot,
    private val baseClient: OkHttpClient = AgentHttpClient.client,
    oauthAccessTokenProvider: ((ApiConnectorDefinition, Boolean) -> String)? = null,
    secretStore: McpSecretStore? = null,
    private val allowPrivateEndpoints: Boolean = false,
    vaultRepository: CredentialVaultRepository? = null,
    private val forManualTest: Boolean = false,
) : CapabilityToolProvider {
    private val appContext = context.applicationContext
    private val secrets = secretStore ?: McpSecretStore(appContext)
    private val vault = vaultRepository ?: CredentialVaultRepository(appContext)
    private val oauthClient = ApiOAuth2Client(
        context = appContext,
        baseClient = baseClient,
        secretStore = secrets,
        allowPrivateEndpoints = allowPrivateEndpoints,
    )
    private val oauthAccessToken: suspend (ApiConnectorDefinition, Boolean) -> String =
        if (oauthAccessTokenProvider != null) {
            { connector, forceRefresh -> oauthAccessTokenProvider.invoke(connector, forceRefresh) }
        } else {
            { connector, forceRefresh -> oauthClient.accessTokenSuspend(connector, forceRefresh) }
        }
    private val hasCustomOauthProvider = oauthAccessTokenProvider != null
    private val client = ApiConnectorSsrfGuard.applyToClient(
        builder = baseClient.newBuilder().guardSingleHttpDispatch(),
        baseDns = baseClient.dns,
        allowPrivateEndpoints = allowPrivateEndpoints,
    )
        .callTimeout(90, TimeUnit.SECONDS)
        .build()
    private val http = CapabilityHttpSession(client)
    private val privateHttp by lazy {
        CapabilityHttpSession(
            ApiConnectorSsrfGuard.applyToClient(baseClient.newBuilder().guardSingleHttpDispatch(), baseClient.dns, allowPrivateEndpoints = true)
                .callTimeout(90, TimeUnit.SECONDS).build(),
        )
    }
    private val privateOauthClient by lazy {
        ApiOAuth2Client(appContext, baseClient, secrets, allowPrivateEndpoints = true)
    }
    private var privateHttpUsed = false
    private var privateOauthUsed = false

    private suspend fun resolveOauthToken(connector: ApiConnectorDefinition, forceRefresh: Boolean): String =
        if (hasCustomOauthProvider || allowPrivateEndpoints || !connector.allowPrivateEndpoints) {
            oauthAccessToken(connector, forceRefresh)
        } else {
            privateOauthUsed = true
            privateOauthClient.accessTokenSuspend(connector, forceRefresh)
        }

    override fun contains(toolName: String): Boolean = snapshot.resolve(toolName) != null

    fun recipientCredentialRevision(connector: ApiConnectorDefinition): String? = when {
        connector.authType == ApiConnectorAuthType.OAUTH2 -> oauthClient.grantRevision(connector.id)
        ApiConnectorAuthType.isVaultBacked(connector.authType) ->
            connector.vaultEntryId?.let { vault.revision(it) }
        else -> secrets.encryptedSnapshot(apiConnectorSecretKey(connector.id))?.let { RunHostIdentity.of("api-grant", it).value }
    }

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        if (http.isClosed) return failure("API_EXECUTOR_CLOSED", "该任务的外部连接已关闭")
        val tool = snapshot.resolve(toolCall.name) ?: return failure(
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
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (paused: AgentRunPauseException) {
            throw paused
        } catch (ssrf: ApiConnectorSsrfException) {
            failure(ApiConnectorSsrfGuard.CODE_SSRF_BLOCKED, ssrf.message ?: "已阻止访问非公网地址")
        } catch (error: Exception) {
            val safe = error as? ApiConnectorException
            failure(
                if (http.isClosed) "API_EXECUTOR_CLOSED" else safe?.code ?: "API_CALL_FAILED",
                if (http.isClosed) "该任务的外部连接已关闭" else safe?.message ?: "API 调用失败",
            )
        }
    }

    override fun close() {
        http.close()
        if (privateHttpUsed) privateHttp.close()
        if (privateOauthUsed) privateOauthClient.close()
        oauthClient.close()
    }

    private fun connectorStillAuthorized(tool: ApiConnectorRunTool): Boolean = runCatching {
        val current = ApiConnectorStore(appContext).load().firstOrNull { it.id == tool.connector.id }
            ?: return@runCatching false
        val actionOk = if (forManualTest) current.actions.any { it.name == tool.action.name }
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
            privateHttpUsed = true
            privateHttp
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
        val oauthBearer = if (tool.connector.authType == ApiConnectorAuthType.OAUTH2) {
            resolveOauthToken(tool.connector, false)
        } else null
        val vaultHeaders = if (ApiConnectorAuthType.isVaultBacked(tool.connector.authType)) {
            val resolved = vault.resolveRequestHeadersForUrl(url.toString(), entryId = tool.connector.vaultEntryId)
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
        if (!connectorStillAuthorized(tool)) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        if (!io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.isEgressRecipientCurrent()) {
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
        if (!connectorStillAuthorized(tool)) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        val retried = request.newBuilder()
            .header("Authorization", "Bearer " + resolveOauthToken(tool.connector, true))
            .build()
        if (!connectorStillAuthorized(tool)) return failure("API_CREDENTIAL_REVOKED", "API 连接已断开或授权已撤销")
        if (!io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.isEgressRecipientCurrent()) {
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
