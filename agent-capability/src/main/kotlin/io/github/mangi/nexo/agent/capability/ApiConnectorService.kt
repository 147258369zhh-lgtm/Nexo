package io.github.mangi.nexo.agent.capability

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray

class ApiConnectorService(
    context: Context,
    private val baseClient: OkHttpClient = AgentHttpClient.client,
    connectorStore: ApiConnectorStore? = null,
    secretStore: McpSecretStore,
    private val allowPrivateEndpoints: Boolean = false,
    vaultRepository: CredentialVaultRepository,
    private val recipientCurrent: () -> Boolean,
) : io.github.mangi.nexo.agent.control.ApiConnectorSwitches {
    private val appContext = context.applicationContext
    private val store = connectorStore ?: ApiConnectorStore(appContext)
    private val secrets = secretStore
    private val vault = vaultRepository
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

    override fun connectors(): List<ApiConnectorDefinition> = store.load()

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
        synchronized(MUTATION_LOCK) {
            verifyCredentialOrigin(existing, updated.baseUrl)
            store.replaceIfCurrent(existing, updated)
        }
        ApiConnectorImportResult(updated, parsed.skippedOperations)
    }

    /** A downloaded spec must not redirect an existing grant to another origin. */
    private fun verifyCredentialOrigin(current: ApiConnectorDefinition, nextBaseUrl: String) {
        if (current.authType == ApiConnectorAuthType.NONE) return
        val before = current.baseUrl.toHttpUrl()
        val after = nextBaseUrl.toHttpUrl()
        if (before.scheme == after.scheme && before.host == after.host && before.port == after.port) return
        val carriesCredential = when {
            current.authType == ApiConnectorAuthType.OAUTH2 -> oauthClient.grantRevision(current.id) != null
            ApiConnectorAuthType.isVaultBacked(current.authType) ->
                current.vaultEntryId?.let { vault.matchesUrl(it, nextBaseUrl) } == true
            else -> secrets.encryptedSnapshot(apiConnectorSecretKey(current.id)) != null
        }
        if (carriesCredential) {
            throw ApiConnectorException("CREDENTIAL_ORIGIN_CHANGED", "API 连接已变化，请重新操作")
        }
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
        // Blank input preserves an existing API token, never an entire OAuth bundle.
        if (existing.authType == ApiConnectorAuthType.OAUTH2 &&
            (next.authType == ApiConnectorAuthType.BEARER || next.authType == ApiConnectorAuthType.HEADER) &&
            credential.isBlank()
        ) {
            throw ApiConnectorException("CREDENTIAL_REQUIRED", "该连接需要填写访问令牌")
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
        val tool = ApiConnectorRunTool(testToolName, connector, action)
        return executor(listOf(tool), forManualTest = true).use { it.execute(AgentToolProtocol.ToolCall("manual-test", testToolName, argumentsJson)) }
    }

    internal fun executor(tools: List<ApiConnectorRunTool>, forManualTest: Boolean = false): ApiToolExecutor =
        ApiToolExecutor(
            appContext, tools, baseClient, secretStore = secrets,
            allowPrivateEndpoints = allowPrivateEndpoints,
            vaultRepository = vault, recipientCurrent = recipientCurrent, forManualTest = forManualTest,
        )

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
                    writeCredential(connector, credential)
                    store.upsert(connector)
                }
            }
        } catch (failure: Throwable) {
            runCatching { secrets.restoreEncryptedSnapshot(apiConnectorSecretKey(connectorId), previousSecret) }
            runCatching { store.save(previousConnectors) }
            throw failure
        }
    }

    override fun setEnabled(connectorId: String, enabled: Boolean): List<ApiConnectorDefinition> = synchronized(MUTATION_LOCK) {
        val current = store.load().firstOrNull { it.id == connectorId }
            ?: throw ApiConnectorException("CONNECTOR_NOT_FOUND", "API 连接不存在")
        store.upsert(current.copy(enabled = enabled, updatedAt = System.currentTimeMillis()))
    }

    override fun setActionEnabled(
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
            val current = store.load().firstOrNull { it.id == connector.id }
                ?: throw ApiConnectorException("CONNECTOR_CHANGED", "API 连接已变化，请重新操作")
            // The settings screen may hold an old immutable row while an async import,
            // disconnect, or auth-mode change completes. Never bind that stale input to
            // a replacement connector sharing the same id.
            if (current != connector) {
                throw ApiConnectorException("CONNECTOR_CHANGED", "API 连接已变化，请重新操作")
            }
            val key = apiConnectorSecretKey(connector.id)
            val previousSecret = secrets.encryptedSnapshot(key)
            try {
                writeCredential(current, credential)
            } catch (failure: Throwable) {
                runCatching { secrets.restoreEncryptedSnapshot(key, previousSecret) }
                throw failure
            }
        }
    }

    private fun writeCredential(
        connector: ApiConnectorDefinition,
        credential: String,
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

    fun bindings(tools: List<ApiConnectorRunTool>): List<RunHostBinding> = tools.groupBy { it.connector.id }.map { (id, rows) ->
        val snapshot = rows.associateBy(ApiConnectorRunTool::modelName)
        val schemas = JSONArray().also { ApiConnectorRunTool.appendModelTools(rows, it) }
        val descriptors = rows.map { tool ->
            val effect = if (tool.action.isReadOnly) io.github.zhh_lgtm.nexo.kernel.api.EffectClass.READ
                else io.github.zhh_lgtm.nexo.kernel.api.EffectClass.HIGH_RISK
            io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor(tool.modelName, "api", "${tool.connector.name}: ${tool.action.description}".take(180),
                tool.action.description.ifBlank { "API ${tool.action.name}" }, "nexo-api://${tool.modelName}/input", effectClass = effect,
                replayPolicy = NexoToolEffectClassifier.replayPolicy(effect), timeoutMs = 90_000,
                hostKind = io.github.zhh_lgtm.nexo.kernel.api.HostKind.CONNECTOR)
        }
        val executor = executor(rows)
        RunHostBinding(RunHostIdentity.of("api", id), descriptors, schemas, executor, available = { name ->
            val frozen = snapshot[name]!!
            val current = store.load().firstOrNull { it.id == id }
            current != null && current.enabled && current.createdAt == frozen.connector.createdAt &&
                current.baseUrl == frozen.connector.baseUrl &&
                current.authType == frozen.connector.authType && current.authHeaderName == frozen.connector.authHeaderName &&
                current.oauth == frozen.connector.oauth && current.vaultEntryId == frozen.connector.vaultEntryId &&
                current.allowPrivateEndpoints == frozen.connector.allowPrivateEndpoints &&
                current.activeActions.any { it == frozen.action }
        }, displayName = rows.first().connector.name, recipient = recipient@ { name ->
            val tool = snapshot[name] ?: return@recipient null
            val connector = tool.connector
            val credential = if (connector.authType == ApiConnectorAuthType.NONE) null else {
                executor.recipientCredentialRevision(connector) ?: return@recipient null
            }
            JSONArray(listOf(connector.createdAt, connector.baseUrl, connector.authType, connector.authHeaderName,
                connector.oauth?.toString(), connector.vaultEntryId, tool.action.method, tool.action.path, credential)).toString()
        })
    }

    fun runTools(): List<ApiConnectorRunTool> {
        val runners = mutableListOf<ApiConnectorRunTool>()
        try {
            for (connector in connectors()) {
                if (!connector.enabled || !credentialAvailable(connector)) continue
                for (action in connector.activeActions) {
                    runners += ApiConnectorRunTool(
                        modelName = ApiConnectorRunTool.modelToolName(connector.id, action.name),
                        connector = connector,
                        action = action,
                    )
                    if (runners.size == MAX_RUN_TOOLS) return runners
                }
            }
        } catch (failure: ApiConnectorException) {
            if (failure.code != "CONNECTOR_CONFIG_CORRUPT") throw failure
            return emptyList()
        }
        return runners
    }

    companion object {
        private const val MAX_RUN_TOOLS = 64
        val MUTATION_LOCK = Any()
        private const val MAX_SPEC_BYTES = 2 * 1024 * 1024
    }
}
