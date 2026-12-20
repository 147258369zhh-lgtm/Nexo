package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.mcp.McpPresetServerIds

import android.content.Context
import io.github.mangi.nexo.agent.mcp.McpHttpAuthorization
import io.github.mangi.nexo.agent.mcp.McpConnectorAuthorization
import io.github.mangi.nexo.agent.mcp.mcpStdioCredentialBinding
import io.github.mangi.nexo.agent.mcp.validateMcpStdioEnvironment
import io.github.mangi.nexo.agent.mcp.McpClientFactory
import io.github.mangi.nexo.agent.mcp.McpServerOperations
import io.github.mangi.nexo.agent.mcp.mcpOAuthFlow
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthClient
import io.github.mangi.nexo.agent.mcp.McpOAuthCredential
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.mcp.McpOAuthError
import io.github.mangi.nexo.agent.mcp.McpOAuthException
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.McpOAuthAndroidCoordinator
import io.github.mangi.nexo.agent.mcp.McpOAuthRepositoryBridge
import io.github.mangi.nexo.agent.mcp.mcpOAuthHttpsUrl
import io.github.mangi.nexo.agent.mcp.mcpOAuthResource
import io.github.mangi.nexo.agent.mcp.oauthCheck
import io.github.mangi.nexo.agent.mcp.requirePublicOAuthHost
import io.github.mangi.nexo.agent.mcp.validateMcpProtectedEndpoint
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.storage.withTransaction
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.McpServerDao
import io.github.mangi.nexo.data.db.toDomain
import io.github.mangi.nexo.data.db.toEntity
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class McpServerStore<DB : RoomDatabase>(
    private val databaseFor: (Context) -> DB,
    private val serverDao: (DB) -> McpServerDao,
    private val secretStoreFor: (Context) -> McpSecretStore,
    private val missingMessage: (Context) -> String,
    startTimer: (Context, RuntimePhase) -> (RuntimePhaseOutcome) -> Unit,
) : McpConnections {
    val clients = McpClientFactory(::context)
    val operations = McpServerOperations(this, clients)
    val oauth: McpOAuthAndroidCoordinator = mcpOAuthFlow(startTimer) { app, id ->
        init(app)
        oauthAuthorizationTarget(id)
    }

    private val mutationMutex = Mutex()
    private val oauthRefreshMutexes = Array(64) { Mutex() }
    private val oauthClient by lazy { McpOAuthClient() }
    private val oauthBridge = McpOAuthRepositoryBridge { _, expected, expectedRevision, provider, credential ->
        persistOAuth(expected, expectedRevision, provider, credential, secrets(), oauthStore())
    }
    @Volatile
    private lateinit var applicationContext: Context
    private val enabledCountGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var cachedEnabledServerCount: Int? = null

    fun cachedEnabledServerCountOrNull(): Int? = cachedEnabledServerCount

    private fun invalidateEnabledServerCount() {
        enabledCountGeneration.incrementAndGet()
        cachedEnabledServerCount = null
    }

    private fun cacheEnabledServerCount(generation: Long, count: Int) {
        if (enabledCountGeneration.get() == generation) {
            cachedEnabledServerCount = count
        }
    }

    fun init(context: Context) {
        applicationContext = context.applicationContext
        invalidateEnabledServerCount()
        oauth.installRepositoryBridge(oauthBridge)
    }

    fun serversFlow(): Flow<List<McpServerSetting>> = dao().serversFlow()
        .distinctUntilChanged()
        .map { entities ->
            val generation = enabledCountGeneration.get()
            entities.map { it.toDomain() }.also { servers ->
                cacheEnabledServerCount(generation, servers.count { it.enabled && McpPresetServerIds.visibleToAgent(it) })
            }
        }
        // Tool schemas may contain large JSON documents. Room moves its query off main, but
        // downstream mapping otherwise inherits the UI collector's dispatcher.
        .flowOn(Dispatchers.Default)

    suspend fun servers(): List<McpServerSetting> {
        val generation = enabledCountGeneration.get()
        return dao().servers().map { it.toDomain() }.also { servers ->
            cacheEnabledServerCount(generation, servers.count { it.enabled && McpPresetServerIds.visibleToAgent(it) })
        }
    }

    override suspend fun enabledServers(): List<McpServerSetting> = servers().filter { it.enabled && McpPresetServerIds.visibleToAgent(it) }

    override suspend fun serverById(id: String): McpServerSetting? = dao().serverById(id)?.toDomain()

    override suspend fun connectionSnapshot(id: String): McpConnectionSnapshot? = withContext(Dispatchers.IO) {
        val local = mutationMutex.withLock {
            val server = serverById(id) ?: return@withContext null
            if (server.authorizationType == McpAuthorizationType.OAUTH) null else staticSnapshot(server)
        }
        local ?: oauthSnapshot(id)
    }

    private fun staticSnapshot(server: McpServerSetting): McpConnectionSnapshot {
        val id = server.id
        val secretStore = secrets()
        val protected = if (McpAuthorizationType.isBoundCredential(server.authorizationType)) {
            val endpoint = credentialBinding(server)
            (secretStore.protectedCredential(id, server.authorizationType, endpoint) ?: throw credentialsMissing()).also {
                validateCredential(server, it)
            }
        } else null
        return McpConnectionSnapshot(server, bearerToken(server), revision(secretStore, server), protected)
    }

    override suspend fun oauthConnectionSnapshot(id: String, grant: String): McpConnectionSnapshot? =
        withContext(Dispatchers.IO) { oauthSnapshot(id, grant) }

    override suspend fun oauthServerIfGrantCurrent(id: String, grant: String): McpServerSetting? = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val server = serverById(id) ?: return@withLock null
            server.takeIf {
                it.authorizationType == McpAuthorizationType.OAUTH && oauthGrantRevision(secrets(), id) == grant &&
                    oauthStore().revision(id) != null
            }
        }
    }

    private suspend fun oauthSnapshot(id: String, expectedGrant: String? = null): McpConnectionSnapshot? =
        oauthRefreshMutexes[(id.hashCode() and Int.MAX_VALUE) % oauthRefreshMutexes.size].withLock refresh@{
            val state = mutationMutex.withLock {
                val server = serverById(id) ?: return@refresh null
                if (server.authorizationType != McpAuthorizationType.OAUTH) {
                    return@refresh if (expectedGrant == null) staticSnapshot(server) else null
                }
                val store = secrets()
                val grant = oauthGrantRevision(store, id) ?: throw oauthReconnect()
                if (expectedGrant != null && grant != expectedGrant) return@refresh null
                val provider = loadOAuthProvider(store, server) ?: throw oauthReconnect()
                val credential = oauthStore().load(id, provider) ?: throw oauthReconnect()
                val now = System.currentTimeMillis()
                val lifetime = credential.expiresAtMillis?.minus(now)
                if (lifetime == null || lifetime > 30_000 || (lifetime > 0 && !credential.canRefresh)) {
                    return@refresh resolvedOAuth(server, credential, revision(store, server), grant)
                }
                OAuthState(server, checkNotNull(revision(store, server)), grant, provider, credential)
            }
            val replacement = try {
                oauthClient.refresh(state.provider, state.credential)
            } catch (failure: McpOAuthException) {
                if (failure.reason == McpOAuthError.REAUTHORIZATION_REQUIRED) withContext(NonCancellable) {
                    mutationMutex.withLock {
                        if (currentOAuth(state) != null) {
                            // Removing the token slot changes revision even when the provider binding survives.
                            oauthStore().removeIfCurrent(id, state.provider, state.credential)
                        }
                    }
                }
                throw failure
            }
            // Once the provider rotates the token, try to persist it even if the requesting run is cancelled.
            withContext(NonCancellable) {
                mutationMutex.withLock {
                    val current = currentOAuth(state) ?: throw McpOAuthException(McpOAuthError.BINDING_MISMATCH)
                    oauthCheck(oauthStore().replaceIfCurrent(id, state.provider, state.credential, replacement),
                        McpOAuthError.BINDING_MISMATCH)
                    resolvedOAuth(current, replacement, revision(secrets(), current), state.grant)
                }
            }
        }

    private class OAuthState(val server: McpServerSetting, val revision: String, val grant: String,
        val provider: McpOAuthProvider, val credential: McpOAuthCredential)

    private suspend fun currentOAuth(expected: OAuthState): McpServerSetting? =
        serverById(expected.server.id)?.takeIf {
            it.createdAt == expected.server.createdAt && it.sameConnectionAs(expected.server) &&
                revision(secrets(), it) == expected.revision
        }

    private fun resolvedOAuth(server: McpServerSetting, credential: McpOAuthCredential, revision: String?,
        grant: String): McpConnectionSnapshot {
        if (credential.bearerAuthorization(server.url) == null) throw oauthReconnect()
        return McpConnectionSnapshot(server, credential.accessToken, revision, oauthGrantRevision = grant)
    }

    private fun oauthGrantRevision(store: McpSecretStore, id: String): String? = store.oauthBindingSnapshot(id)?.let {
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8)),
        )
    }

    @androidx.annotation.VisibleForTesting(otherwise = androidx.annotation.VisibleForTesting.PRIVATE)
    suspend fun persistOAuth(expected: McpServerSetting, expectedRevision: String?, provider: McpOAuthProvider,
        credential: McpOAuthCredential, store: McpSecretStore, tokens: McpOAuthCredentialStore): Boolean = mutationMutex.withLock {
        val server = serverById(expected.id) ?: return@withLock false
        if (!server.enabled || !expected.enabled || server.createdAt != expected.createdAt || !server.sameConnectionAs(expected) ||
            !McpConnectorAuthorization.acceptsOAuthRegistration(server) || revision(store, server) != expectedRevision) return@withLock false
        val resource = oauthResource(server)
        if (provider.binding.resource != resource || credential.binding != provider.binding ||
            credential.bearerAuthorization(server.url) == null) return@withLock false
        withSecretRollback(store, server.id) {
            invalidateCredential(store, server.id)
            if (server.authorizationType != McpAuthorizationType.OAUTH) updateSecret(store, server, null, null)
            store.setOAuthBinding(server.id, server.createdAt, resource, encodeOAuthProvider(provider))
            tokens.save(server.id, provider, credential)
            if (server.authorizationType != McpAuthorizationType.OAUTH) {
                try {
                    check(dao().update(server.copy(authorizationType = McpAuthorizationType.OAUTH,
                        tools = emptyList(), enabledToolNames = emptySet(), lastProtocolVersion = null,
                        toolsExpireAt = null, lastRefreshedAt = null, lastCheckedAt = null, lastHealthyAt = null,
                        lastError = null).toEntity()) == 1)
                } catch (failure: Throwable) {
                    runCatching { tokens.remove(server.id) }.exceptionOrNull()?.let(failure::addSuppressed)
                    throw failure
                }
            }
        }
        invalidateEnabledServerCount()
        true
    }

    suspend fun unlinkOAuth(id: String, expectedCredentialRevision: String?): Boolean = withContext(Dispatchers.IO) {
        mutationMutex.withLock {
            val server = serverById(id) ?: return@withLock false
            val store = secrets()
            if (server.authorizationType != McpAuthorizationType.OAUTH ||
                revision(store, server) != expectedCredentialRevision) return@withLock false
            withSecretRollback(store, id) {
                invalidateCredential(store, id)
                store.restoreOAuthBinding(id, null)
                oauthStore().remove(id)
            }
            oauth.cancel(id)
            true
        }
    }

    private fun oauthReconnect() = McpOAuthException(McpOAuthError.REAUTHORIZATION_REQUIRED)

    private fun oauthResource(server: McpServerSetting): String {
        validateMcpProtectedEndpoint(server).requirePublicOAuthHost()
        return mcpOAuthResource(server.url)
    }

    private fun encodeOAuthProvider(provider: McpOAuthProvider): String = with(provider.binding) {
        JSONObject().put("issuer", issuer).put("clientId", clientId).put("redirectUri", redirectUri)
            .put("authorizationEndpoint", provider.authorizationEndpoint.toString()).put("tokenEndpoint", tokenEndpoint.toString())
            .toString()
    }

    private fun loadOAuthProvider(store: McpSecretStore, server: McpServerSetting): McpOAuthProvider? {
        val resource = oauthResource(server)
        val json = store.oauthBinding(server.id, server.createdAt, resource) ?: return null
        return try {
            val body = JSONObject(json)
            val endpoint = mcpOAuthHttpsUrl(body.getString("tokenEndpoint")).also { it.requirePublicOAuthHost() }
            val authorization = mcpOAuthHttpsUrl(body.getString("authorizationEndpoint")).also { it.requirePublicOAuthHost() }
            McpOAuthProvider(McpOAuthBinding(resource, body.getString("issuer"), body.getString("clientId"),
                body.getString("redirectUri"), endpoint), authorization, emptyList(), false)
        } catch (_: Exception) {
            throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
        }
    }

    private fun oauthStore() = McpOAuthCredentialStore(context())

    private fun invalidateCredential(store: McpSecretStore, id: String) =
        store.setCredentialGeneration(id, UUID.randomUUID().toString())

    /** Includes disabled records so callers can check enabled on the same snapshot as the revision. */
    suspend fun oauthAuthorizationTarget(id: String): Pair<McpServerSetting?, String?> = mutationMutex.withLock {
        val server = serverById(id)
        server to server?.let { revision(secrets(), it) }
    }

    suspend fun credentialRevision(id: String): String? = oauthAuthorizationTarget(id).second

    suspend fun add(server: McpServerSetting, bearerToken: String): McpServerSetting {
        require(!McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType) &&
            server.authorizationType != McpAuthorizationType.STDIO_ENV) { "请使用对应的 MCP 凭据" }
        return addConnection(server, bearerToken, null)
    }

    suspend fun addWithCredential(server: McpServerSetting, credential: McpCredential): McpServerSetting {
        validateCredential(server, credential)
        return addConnection(server, null, credential)
    }

    /** Imports non-secret configuration. Missing credentials are reported when the server is used. */
    suspend fun addUnconfigured(server: McpServerSetting): McpServerSetting = addConnection(server, null, null)

    private suspend fun addConnection(server: McpServerSetting, bearerToken: String?, credential: McpCredential?): McpServerSetting =
        mutationMutex.withLock {
            if (McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType)) validateMcpProtectedEndpoint(server)
            if (server.authorizationType == McpAuthorizationType.OAUTH) oauthResource(server)
            if (server.authorizationType == McpAuthorizationType.STDIO_ENV) mcpStdioCredentialBinding(server)
            val added = server.copy(
                id = server.id.ifBlank { UUID.randomUUID().toString() },
                sortOrder = (servers().maxOfOrNull { it.sortOrder } ?: -1) + 1,
            )
            require(serverById(added.id) == null) { "MCP 服务器已存在" }
            val secretStore = secrets()
            withSecretRollback(secretStore, added.id) {
                invalidateCredential(secretStore, added.id)
                updateSecret(secretStore, added, bearerToken, credential)
                secretStore.restoreOAuthBinding(added.id, null)
                dao().insert(added.toEntity())
            }
            invalidateEnabledServerCount()
            added
        }

    suspend fun update(
        expected: McpServerSetting,
        server: McpServerSetting,
        bearerToken: String? = null,
        expectedCredentialRevision: String? = null,
    ) = updateConnection(expected, server, bearerToken, null, bearerToken != null, expectedCredentialRevision)

    suspend fun ensureEnabledServer(target: McpServerSetting): McpServerSetting = withContext(Dispatchers.IO) {
        val current = serverById(target.id) ?: target
        if (current.enabled) current else {
            update(current, current.copy(enabled = true))
            serverById(current.id) ?: current.copy(enabled = true)
        }
    }

    suspend fun discoverAndAdd(draft: McpServerSetting, token: String): McpServerSetting =
        add(operations.discover(draft, token), token)

    suspend fun saveCredentialEdit(
        current: McpServerSetting,
        personalToken: Boolean,
        credentialName: String,
        entered: String,
        protectedValue: McpCredential?,
        revision: String?,
    ) {
        when {
            personalToken -> savePersonalToken(current, entered, revision)
            current.authorizationType == McpAuthorizationType.URL_KEY ->
                saveUrlKeyInput(current, credentialName, entered, revision)
            McpAuthorizationType.isBoundCredential(current.authorizationType) ->
                updateWithCredential(current, current, protectedValue, revision)
            else -> update(
                current,
                current.copy(authorizationType = if (entered.isBlank()) McpAuthorizationType.NONE else McpAuthorizationType.BEARER),
                bearerToken = entered,
                expectedCredentialRevision = revision,
            )
        }
    }

    /** Explicit local input only; never fetch web sessions or interpret install commands. */
    private suspend fun savePersonalToken(server: McpServerSetting, input: String, expectedRevision: String?) {
        require(McpConnectorAuthorization.officialCredentialPage(server) != null) { "腾讯会议 MCP 连接配置已变化" }
        val credential = if (server.authorizationType == McpAuthorizationType.HEADERS && input.isBlank()) null
            else McpConnectorAuthorization.personalTokenCredential(input)
        val mode = if (credential == null) McpAuthorizationType.NONE else McpAuthorizationType.HEADERS
        withContext(Dispatchers.IO) {
            if (credential != null) operations.discoverWithCredential(server.copy(authorizationType = mode), credential)
            // Repository checks both the saved connection and its credential revision before replacing it.
            updateWithCredential(server, server.copy(authorizationType = mode), credential, expectedRevision)
        }
    }

    suspend fun saveUrlKeyInput(server: McpServerSetting, name: String, input: String, expectedRevision: String?) {
        require(server.authorizationType == McpAuthorizationType.URL_KEY)
        if (input.isBlank()) return
        updateWithCredential(server, server, McpCredential.UrlKey(name.trim(), input.trim()), expectedRevision)
    }

    suspend fun updateWithCredential(
        expected: McpServerSetting,
        server: McpServerSetting,
        credential: McpCredential?,
        expectedCredentialRevision: String?,
    ) = updateConnection(expected, server, null, credential, true, expectedCredentialRevision)

    private suspend fun updateConnection(
        expected: McpServerSetting,
        server: McpServerSetting,
        bearerToken: String?,
        credential: McpCredential?,
        replaceCredential: Boolean,
        expectedCredentialRevision: String?,
    ) = mutationMutex.withLock {
        val secretStore = secrets()
        var beforeWrite: SecretsSnapshot? = null
        var clearOAuth = false
        var invalidate = false
        try {
            databaseFor(context()).withTransaction {
                val current = requireNotNull(serverById(server.id)) { "MCP 服务器不存在" }
                require(current == expected && server.id == expected.id) { "MCP 工具或连接状态已变化，请重新操作" }
                if (replaceCredential) require(revision(secretStore, current) == expectedCredentialRevision) {
                    "MCP 凭据已变化，请重新打开后操作"
                }
                if (McpAuthorizationType.requiresProtectedEndpoint(server.authorizationType)) {
                    validateMcpProtectedEndpoint(server)
                    require(bearerToken == null) { "请使用对应的 MCP 凭据" }
                }
                if (server.authorizationType == McpAuthorizationType.OAUTH) oauthResource(server)
                if (server.authorizationType == McpAuthorizationType.STDIO_ENV) mcpStdioCredentialBinding(server)
                if (credential != null) validateCredential(server, credential)
                val targetChanged = current.url != server.url || current.transportType != server.transportType ||
                    current.launchCommand != server.launchCommand || current.stdioCommand != server.stdioCommand ||
                    current.stdioArguments != server.stdioArguments || current.workingDirectory != server.workingDirectory ||
                    current.linuxBackend != server.linuxBackend || current.executionTarget != server.executionTarget
                val clearImplicitly = current.authorizationType != server.authorizationType || targetChanged
                val disablingOAuthTarget = current.enabled && !server.enabled && current.transportType == McpTransportType.HTTP &&
                    McpConnectorAuthorization.acceptsOAuthRegistration(current)
                invalidate = clearImplicitly || replaceCredential || current.protocolMode != server.protocolMode || disablingOAuthTarget
                clearOAuth = current.authorizationType == McpAuthorizationType.OAUTH && (clearImplicitly || replaceCredential)
                val updated = if (targetChanged || current.authorizationType != server.authorizationType) {
                    server.copy(tools = emptyList(), enabledToolNames = emptySet(), lastProtocolVersion = null,
                        toolsExpireAt = null, lastRefreshedAt = null, lastCheckedAt = null, lastHealthyAt = null, lastError = null)
                } else if (replaceCredential) {
                    server.copy(lastProtocolVersion = null, toolsExpireAt = null, lastError = null)
                } else server
                if (invalidate) {
                    beforeWrite = secretSnapshot(secretStore, server.id)
                    invalidateCredential(secretStore, server.id)
                }
                if (replaceCredential || clearImplicitly) {
                    updateSecret(secretStore, updated, bearerToken, credential)
                    if (clearOAuth) secretStore.restoreOAuthBinding(server.id, null)
                }
                require(dao().update(updated.toEntity()) == 1) { "MCP 服务器不存在" }
            }
        } catch (failure: Throwable) {
            beforeWrite?.let { restoreSecrets(secretStore, server.id, it, failure) }
            throw failure
        }
        if (invalidate) oauth.cancel(server.id)
        if (clearOAuth) oauthStore().remove(server.id)
        invalidateEnabledServerCount()
    }

    suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) =
        mutationMutex.withLock { databaseFor(context()).withTransaction {
            val server = requireNotNull(serverById(serverId)) { "MCP 服务器不存在" }
            if (enabled) require(toolName in server.uniqueToolNames) { "工具不存在或名称重复，请修正服务后刷新" }
            val names = server.enabledToolNames.toMutableSet()
            if (enabled) names += toolName else names -= toolName
            check(dao().update(server.copy(enabledToolNames = names).toEntity()) == 1)
        } }

    /** A late network response may update its cache, never restore stale user configuration. */
    suspend fun saveDiscovery(expected: McpServerSetting, discovered: McpServerSetting, token: String?): McpServerSetting? =
        saveDiscoveryIfCurrent(expected, discovered) { current ->
            !McpAuthorizationType.requiresProtectedEndpoint(current.authorizationType) &&
                current.authorizationType != McpAuthorizationType.STDIO_ENV && bearerToken(current) == token
        }

    override suspend fun saveDiscovery(connection: McpConnectionSnapshot, discovered: McpServerSetting): McpServerSetting? =
        saveDiscoveryIfCurrent(connection.server, discovered) { revision(secrets(), it) == connection.credentialRevision }

    private suspend fun saveDiscoveryIfCurrent(expected: McpServerSetting, discovered: McpServerSetting,
        matches: (McpServerSetting) -> Boolean): McpServerSetting? =
        mutationMutex.withLock { databaseFor(context()).withTransaction {
            val current = serverById(expected.id) ?: return@withTransaction null
            if (current.createdAt != expected.createdAt || !current.sameConnectionAs(expected) || !matches(current)) return@withTransaction null
            val available = discovered.uniqueToolNames.intersect(current.uniqueToolNames)
            val merged = current.copy(
                tools = discovered.tools, enabledToolNames = current.enabledToolNames.intersect(available),
                lastProtocolVersion = discovered.lastProtocolVersion, toolsExpireAt = discovered.toolsExpireAt,
                lastRefreshedAt = discovered.lastRefreshedAt, lastCheckedAt = discovered.lastCheckedAt,
                lastHealthyAt = discovered.lastHealthyAt, lastError = discovered.lastError,
            )
            check(dao().update(merged.toEntity()) == 1)
            merged
        } }

    suspend fun recordDiscoveryFailure(expected: McpServerSetting, token: String?, message: String) =
        recordDiscoveryFailureIfCurrent(expected, message) { current ->
            !McpAuthorizationType.requiresProtectedEndpoint(current.authorizationType) &&
                current.authorizationType != McpAuthorizationType.STDIO_ENV && bearerToken(current) == token
        }

    override suspend fun recordDiscoveryFailure(connection: McpConnectionSnapshot, message: String) =
        recordDiscoveryFailureIfCurrent(connection.server, message) { revision(secrets(), it) == connection.credentialRevision }

    private suspend fun recordDiscoveryFailureIfCurrent(expected: McpServerSetting, message: String,
        matches: (McpServerSetting) -> Boolean) {
        mutationMutex.withLock { databaseFor(context()).withTransaction {
            val current = serverById(expected.id) ?: return@withTransaction
            if (current.createdAt != expected.createdAt || !current.sameConnectionAs(expected) || !matches(current)) return@withTransaction
            dao().update(current.copy(lastCheckedAt = System.currentTimeMillis(), lastError = message.take(500)).toEntity())
        } }
    }

    suspend fun delete(serverId: String) = mutationMutex.withLock {
        val secretStore = secrets()
        withSecretRollback(secretStore, serverId) {
            databaseFor(context()).withTransaction {
                requireNotNull(serverById(serverId)) { "MCP 服务器不存在" }
                secretStore.clear(serverId)
                secretStore.restoreProtectedEncryptedSnapshot(serverId, null)
                secretStore.restoreOAuthBinding(serverId, null)
                require(dao().delete(serverId) == 1) { "MCP 服务器不存在" }
            }
        }
        oauth.cancel(serverId)
        oauthStore().remove(serverId)
        secretStore.setCredentialGeneration(serverId, null)
        invalidateEnabledServerCount()
    }

    fun bearerToken(server: McpServerSetting): String? {
        if (server.authorizationType != McpAuthorizationType.BEARER) return null
        return secrets().bearerToken(server.id) ?: throw credentialsMissing()
    }

    fun credentialStatus(serverId: String): McpCredentialStatus = kotlinx.coroutines.runBlocking(Dispatchers.IO) {
        mutationMutex.withLock {
            val server = serverById(serverId) ?: return@withLock McpCredentialStatus.MISSING
            val secretStore = secrets()
            when (server.authorizationType) {
                McpAuthorizationType.BEARER -> secretStore.credentialStatus(serverId)
                McpAuthorizationType.NONE -> McpCredentialStatus.MISSING
                McpAuthorizationType.OAUTH -> try {
                    val provider = loadOAuthProvider(secretStore, server)
                    val credential = provider?.let { oauthStore().load(serverId, it) }
                    if (credential == null) McpCredentialStatus.MISSING
                    else if (credential.canRefresh || credential.bearerAuthorization(server.url) != null) McpCredentialStatus.AVAILABLE
                    else McpCredentialStatus.MISSING
                } catch (_: Exception) { McpCredentialStatus.UNAVAILABLE }
                else -> try {
                    val endpoint = credentialBinding(server)
                    val credential = secretStore.protectedCredential(serverId, server.authorizationType, endpoint)
                    if (credential == null) McpCredentialStatus.MISSING else {
                        validateCredential(server, credential)
                        McpCredentialStatus.AVAILABLE
                    }
                } catch (_: Exception) { McpCredentialStatus.UNAVAILABLE }
            }
        }
    }

    fun appContext(): Context = context()

    private fun credentialsMissing() = McpCredentialsUnavailable(missingMessage(context()))

    private fun revision(store: McpSecretStore, server: McpServerSetting): String? {
        val slot = when {
            server.authorizationType == McpAuthorizationType.OAUTH -> store.oauthBindingSnapshot(server.id)?.let { binding ->
                "$binding:${oauthStore().revision(server.id).orEmpty()}"
            }
            McpAuthorizationType.isBoundCredential(server.authorizationType) -> store.protectedEncryptedSnapshot(server.id)
            server.authorizationType == McpAuthorizationType.BEARER -> store.encryptedSnapshot(server.id)
            else -> null
        }
        val generation = store.credentialGeneration(server.id)
        if (slot == null && generation == null) return null
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest("${generation.orEmpty()}\u0000${slot.orEmpty()}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun credentialBinding(server: McpServerSetting): String =
        if (server.authorizationType == McpAuthorizationType.STDIO_ENV) mcpStdioCredentialBinding(server)
        else validateMcpProtectedEndpoint(server).toString()

    private fun validateCredential(server: McpServerSetting, credential: McpCredential) {
        if (credential is McpCredential.StdioEnvironment) validateMcpStdioEnvironment(server, credential)
        else McpHttpAuthorization.create(server, null, credential)
    }

    private fun updateSecret(store: McpSecretStore, server: McpServerSetting, bearer: String?, credential: McpCredential?) {
        if (credential != null) {
            store.setProtectedCredential(server.id, credentialBinding(server), credential)
        } else {
            store.restoreProtectedEncryptedSnapshot(server.id, null)
        }
        if (server.authorizationType == McpAuthorizationType.BEARER && bearer != null) store.setBearerToken(server.id, bearer)
        else store.clear(server.id)
    }

    private class SecretsSnapshot(val bearer: String?, val protected: String?, val oauthBinding: String?, val generation: String?)

    private fun secretSnapshot(store: McpSecretStore, id: String) =
        SecretsSnapshot(store.encryptedSnapshot(id), store.protectedEncryptedSnapshot(id), store.oauthBindingSnapshot(id),
            store.credentialGeneration(id))

    private fun restoreSecrets(store: McpSecretStore, id: String, before: SecretsSnapshot, failure: Throwable) {
        runCatching { store.restoreEncryptedSnapshot(id, before.bearer) }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { store.restoreProtectedEncryptedSnapshot(id, before.protected) }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { store.restoreOAuthBinding(id, before.oauthBinding) }.exceptionOrNull()?.let(failure::addSuppressed)
        runCatching { store.setCredentialGeneration(id, before.generation) }.exceptionOrNull()?.let(failure::addSuppressed)
    }

    private inline fun <T> withSecretRollback(store: McpSecretStore, id: String, operation: () -> T): T {
        val before = secretSnapshot(store, id)
        try { return operation() } catch (failure: Throwable) {
            restoreSecrets(store, id, before, failure)
            throw failure
        }
    }

    private fun dao() = serverDao(databaseFor(context()))

    private fun secrets() = secretStoreFor(context())

    private fun context(): Context {
        check(::applicationContext.isInitialized) {
            "McpServerRepository.init(context) must be called in Application.onCreate()"
        }
        return applicationContext
    }
}
