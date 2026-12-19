package io.github.mangi.nexo.agent.mcp

import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job

/**
 * Install at repository startup. Under its mutation guard, recheck id, creation time, connection fields
 * and expected revision before saving to [McpOAuthCredentialStore]. False means the target changed.
 * An OAuth revision must include the OAuth slot, and unlink/removal/connection changes must clear it.
 */
internal fun interface McpOAuthRepositoryBridge {
    suspend fun persist(
        context: Context,
        expectedServer: McpServerSetting,
        expectedCredentialRevision: String?,
        provider: McpOAuthProvider,
        credential: McpOAuthCredential,
    ): Boolean
}

enum class McpOAuthAndroidPhase { IDLE, DISCOVERING, AWAITING_BROWSER, EXCHANGING, CONNECTED, FAILED, CANCELLED }

/** Safe for UI collection: no URL, verifier, state nonce, authorization code or credentials. */
data class McpOAuthAndroidStatus(
    val phase: McpOAuthAndroidPhase,
    val serverId: String? = null,
    val error: McpOAuthError? = null,
    val attemptId: String? = null,
) {
    val isActive: Boolean get() = phase == McpOAuthAndroidPhase.DISCOVERING ||
        phase == McpOAuthAndroidPhase.AWAITING_BROWSER || phase == McpOAuthAndroidPhase.EXCHANGING

    fun belongsTo(serverId: String, attemptId: String?): Boolean =
        attemptId != null && this.serverId == serverId && this.attemptId == attemptId
}

suspend fun restoredMcpDialogStatus(
    serverId: String,
    savedAttemptId: String?,
    status: () -> McpOAuthAndroidStatus,
    restore: suspend () -> Unit,
): McpOAuthAndroidStatus? {
    val before = status()
    restore()
    val current = status()
    return current.takeIf {
        it.isActive || (it.phase == McpOAuthAndroidPhase.CONNECTED &&
            it.serverId == serverId && (it != before || it.belongsTo(serverId, savedAttemptId))) ||
            (it.phase == McpOAuthAndroidPhase.FAILED && it != before && (it.serverId == null || it.serverId == serverId))
    }
}

/** Owns only the app-side handoff. Browser launch and callback routing are caller responsibilities. */
internal fun mcpOAuthFlow(
    startTimer: (Context, RuntimePhase) -> (RuntimePhaseOutcome) -> Unit,
    savedConnection: suspend (Context, String) -> Pair<McpServerSetting?, String?>,
) = McpOAuthAndroidCoordinator(
    client = McpOAuthClient(),
    startTimer = startTimer,
    pendingStore = ::EncryptedMcpOAuthPendingStore,
    savedConnection = savedConnection,
    verifyResource = { server, credential ->
        val authorization = credential.bearerAuthorization(server.url)
            ?: throw McpOAuthException(McpOAuthError.BINDING_MISMATCH)
        withContext(Dispatchers.IO) {
            McpHttpClient(server.copy(authorizationType = McpAuthorizationType.OAUTH),
                authorization.removePrefix("Bearer ")).use { it.discoverTools() }
        }
    },
)

class McpOAuthAndroidCoordinator internal constructor(
    private val client: McpOAuthClient,
    private val verifyResource: suspend (McpServerSetting, McpOAuthCredential) -> Unit = { _, _ -> },
    private val startTimer: ((Context, RuntimePhase) -> (RuntimePhaseOutcome) -> Unit)? = null,
    private val pendingStore: ((Context) -> McpOAuthPendingStore)? = null,
    private val savedConnection: suspend (Context, String) -> Pair<McpServerSetting?, String?>,
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableStatus = MutableStateFlow(McpOAuthAndroidStatus(McpOAuthAndroidPhase.IDLE))
    val status: StateFlow<McpOAuthAndroidStatus> = mutableStatus.asStateFlow()
    private var bridge: McpOAuthRepositoryBridge? = null
    private var pending: Pending? = null
    private val restoreMutex = Mutex()
    private var restoreChecked = false

    /** Cold start can arrive from the callback Activity or from the user returning to the app. */
    suspend fun restore(context: Context) {
        val storeFor = pendingStore ?: return
        val app = context.applicationContext
        withContext(Dispatchers.IO) {
            restoreMutex.withLock {
                if (restoreChecked) return@withLock
                val store = storeFor(app)
                val saved = try {
                    store.read()
                } catch (failure: McpOAuthException) {
                    if (failure.reason != McpOAuthError.INVALID_CONFIGURATION) throw failure
                    store.clear()
                    mutableStatus.value = ignored(failure.reason)
                    null
                }
                if (saved != null) {
                    val request = synchronized(lock) {
                        val persistence = bridge ?: throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
                        Pending(saved.server.id, saved.attemptId, persistence, app).also {
                            it.store = store
                            it.checkpointed = true
                            it.server = saved.server
                            it.credentialRevision = saved.credentialRevision
                            it.attempt = saved.attempt
                            pending = it
                        }
                    }
                    try {
                        client.remainingLifetime(saved.attempt)
                        val current = try {
                            checkedConnection(app, request)
                        } catch (changed: McpOAuthException) {
                            if (changed.reason == McpOAuthError.BINDING_MISMATCH) throw changed
                            throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
                        }
                        synchronized(lock) {
                            if (pending === request) {
                                request.server = current
                                val redirect = saved.attempt.provider.binding.redirectUri
                                if (redirect != NEXO_MCP_OAUTH_REDIRECT_URI) {
                                    request.listener = McpOAuthLoopback.resume(redirect)
                                }
                                awaitBrowser(app, request, client.remainingLifetime(saved.attempt))
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        // A transient caller cancellation must leave the checkpoint available for retry.
                        synchronized(lock) { if (pending === request) pending = null }
                        throw cancelled
                    } catch (failure: Exception) {
                        if ((failure as? McpOAuthException)?.reason == McpOAuthError.STORE_UNAVAILABLE) {
                            synchronized(lock) { if (pending === request) pending = null }
                            throw failure
                        }
                        finish(request, McpOAuthAndroidPhase.FAILED,
                            (failure as? McpOAuthException)?.reason ?: McpOAuthError.NETWORK)
                    }
                }
                restoreChecked = true
            }
        }
    }

    private suspend fun checkedConnection(context: Context, request: Pending): McpServerSetting {
        val expected = checkNotNull(request.server)
        val (current, revision) = savedConnection(context, request.serverId)
        val enabledMatch = current != null && (current.enabled || isUnverifiedOAuthDraft(current, expected))
        oauthCheck(enabledMatch && current.createdAt == expected.createdAt &&
            current.sameConnectionAs(expected) && revision == request.credentialRevision, McpOAuthError.BINDING_MISMATCH)
        return checkNotNull(current)
    }

    private fun isUnverifiedOAuthDraft(current: McpServerSetting, expected: McpServerSetting): Boolean =
        !current.enabled && !expected.enabled &&
            current.authorizationType == McpAuthorizationType.OAUTH &&
            current.lastHealthyAt == null && current.lastRefreshedAt == null

    /** Install once in the app process before begin; never fall back to a plain bearer credential. */
    internal fun installRepositoryBridge(bridge: McpOAuthRepositoryBridge) = synchronized(lock) {
        check(this.bridge == null || this.bridge === bridge) { "MCP OAuth repository bridge already installed" }
        this.bridge = bridge
    }

    /** [server] is an existing saved HTTP server. Launch returned URL in the external browser. */
    suspend fun begin(
        context: Context, server: McpServerSetting, issuer: String, clientId: String,
        attemptId: String = UUID.randomUUID().toString(),
        clientSecret: String? = null,
    ): String = coroutineScope {
        beginPending(context, server, McpOAuthRegistration(issuer, clientId, clientSecret = clientSecret?.takeIf(String::isNotBlank)), attemptId)
    }

    suspend fun beginAutomatic(
        context: Context, server: McpServerSetting, attemptId: String = UUID.randomUUID().toString(),
    ): String = coroutineScope {
        beginPending(context, server, null, attemptId)
    }

    private suspend fun beginPending(
        context: Context, server: McpServerSetting, registration: McpOAuthRegistration?, attemptId: String,
    ): String {
        if (registration == null && McpConnectorAuthorization.isTencentMeetingEndpoint(server)) {
            throw McpOAuthException(McpOAuthError.UNSUPPORTED_PROVIDER)
        }
        restore(context)
        val job = currentCoroutineContext().job
        val request = synchronized(lock) {
            val persistence = bridge ?: throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
            oauthCheck(pending == null, McpOAuthError.ATTEMPT_IN_PROGRESS)
            Pending(server.id, attemptId, persistence, context.applicationContext).also {
                it.job = job
                pending = it
                publish(it, McpOAuthAndroidPhase.DISCOVERING)
            }
        }
        try {
            registration?.let(::validateMcpOAuthRegistration)
            val (expected, revision) = withContext(Dispatchers.IO) { savedConnection(context.applicationContext, server.id) }
            val enabledOk = expected != null && (expected.enabled || isUnverifiedOAuthDraft(expected, server))
            oauthCheck(enabledOk && expected.createdAt == server.createdAt && expected.sameConnectionAs(server) &&
                server.transportType == McpTransportType.HTTP && McpConnectorAuthorization.acceptsOAuthRegistration(server),
                McpOAuthError.BINDING_MISMATCH)
            // Match the repository's endpoint rules before discovery, not after OAuth consent.
            // A legacy URL carrying a key in its query must never become an OAuth resource indicator.
            mcpOAuthHttpsUrl(server.url)
            try {
                validateMcpProtectedEndpoint(server).requirePublicOAuthHost()
            } catch (_: IllegalArgumentException) {
                throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)
            }
            val challenge = client.probe(server.url, server.protocolMode)
            val listener = if (registration == null) {
                oauthCheck(challenge.any { it.scheme.equals("Bearer", ignoreCase = true) }, McpOAuthError.UNSUPPORTED_PROVIDER)
                McpOAuthLoopback().also { callback ->
                    synchronized(lock) {
                        if (pending !== request) {
                            callback.close()
                            throw McpOAuthException(McpOAuthError.EXPIRED_ATTEMPT)
                        }
                        request.listener = callback
                    }
                }
            } else null
            val provider = if (registration == null) client.discoverAndRegister(server.url, checkNotNull(listener).redirectUri, challenge)
                else client.discover(server.url, registration, challenge)
            val attempt = client.begin(provider)
            withContext(Dispatchers.IO) {
                synchronized(lock) {
                    job.ensureActive()
                    oauthCheck(pending === request, McpOAuthError.EXPIRED_ATTEMPT)
                    request.server = expected
                    request.credentialRevision = revision
                    request.attempt = attempt
                    request.store = pendingStore?.invoke(context.applicationContext)
                    request.store?.save(McpOAuthHandoff(checkNotNull(expected), revision, attemptId, attempt))
                    request.checkpointed = request.store != null
                    request.job = null
                    request.phaseTimer?.invoke(RuntimePhaseOutcome.SUCCESS)
                    awaitBrowser(context.applicationContext, request, client.remainingLifetime(attempt))
                }
            }
            return attempt.authorizationUrl.toString()
        } catch (cancelled: CancellationException) {
            finish(request, McpOAuthAndroidPhase.CANCELLED)
            throw cancelled
        } catch (failure: Exception) {
            val safe = failure as? McpOAuthException ?: McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
            finish(request, McpOAuthAndroidPhase.FAILED, safe.reason)
            throw safe
        }
    }

    private fun awaitBrowser(app: Context, request: Pending, remaining: Long) {
        request.expiry = scope.launch {
            delay(remaining)
            expire(request)
        }
        request.phaseTimer = startTimer?.invoke(request.context, RuntimePhase.AUTH_BROWSER)
        publish(request, McpOAuthAndroidPhase.AWAITING_BROWSER)
        request.listener?.let { listener ->
            scope.launch(Dispatchers.IO) {
                try {
                    listener.await { callback ->
                        completePending(app, callback).belongsTo(request.serverId, request.attemptId)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { finish(request, McpOAuthAndroidPhase.FAILED, McpOAuthError.NETWORK) }
            }
        }
    }

    /** Ignore unrelated, malformed or repeated callbacks; retire the pending attempt if its TTL elapsed. */
    internal suspend fun complete(context: Context, callback: Uri?): McpOAuthAndroidStatus = completePending(context, callback?.toString())

    /** Activity recreation can interrupt observation, but an accepted code is single-use. */
    fun receiveCallback(context: Context, callback: Uri?) = scope.async {
        complete(context, callback)
    }

    private suspend fun completePending(context: Context, callbackUri: String?): McpOAuthAndroidStatus = coroutineScope {
        completeCallback(context, callbackUri)
    }

    private suspend fun completeCallback(context: Context, callbackUri: String?): McpOAuthAndroidStatus {
        if (callbackUri == null) return ignored(McpOAuthError.INVALID_CALLBACK)
        try {
            restore(context)
        } catch (failure: McpOAuthException) {
            return ignored(failure.reason)
        }
        val job = currentCoroutineContext().job
        val request: Pending
        val attempt: McpOAuthAttempt
        synchronized(lock) {
            request = pending ?: return ignored(McpOAuthError.EXPIRED_ATTEMPT)
            attempt = request.attempt ?: return ignored(McpOAuthError.INVALID_CALLBACK)
            if (request.job != null || request.committing) return ignored(McpOAuthError.ATTEMPT_IN_PROGRESS)
            try {
                client.callbackCode(attempt, callbackUri)
            } catch (invalid: McpOAuthException) {
                if (invalid.reason == McpOAuthError.EXPIRED_ATTEMPT) {
                    finish(request, McpOAuthAndroidPhase.FAILED, invalid.reason)
                }
                return ignored(invalid.reason)
            }
            request.job = job
            request.phaseTimer?.invoke(RuntimePhaseOutcome.SUCCESS)
            request.phaseTimer = startTimer?.invoke(request.context, RuntimePhase.AUTH_EXCHANGE)
            publish(request, McpOAuthAndroidPhase.EXCHANGING)
        }
        try {
            withContext(Dispatchers.IO) {
                checkedConnection(context.applicationContext, request)
                synchronized(lock) {
                    job.ensureActive()
                    oauthCheck(pending === request, McpOAuthError.EXPIRED_ATTEMPT)
                    request.consumeCheckpoint()
                }
            }
            val credential = client.complete(attempt, callbackUri)
            withContext(Dispatchers.IO) { checkedConnection(context.applicationContext, request) }
            synchronized(lock) {
                job.ensureActive()
                oauthCheck(pending === request, McpOAuthError.EXPIRED_ATTEMPT)
                request.phaseTimer?.invoke(RuntimePhaseOutcome.SUCCESS)
                request.phaseTimer = startTimer?.invoke(request.context, RuntimePhase.AUTH_RESOURCE)
            }
            try {
                // Confirm that the issued grant can read this exact MCP catalogue before replacing a saved grant.
                verifyResource(checkNotNull(request.server), credential)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw McpOAuthException(McpOAuthError.RESOURCE_VERIFICATION_FAILED)
            }
            synchronized(lock) {
                job.ensureActive()
                oauthCheck(pending === request, McpOAuthError.EXPIRED_ATTEMPT)
                request.committing = true
                request.expiry?.cancel()
            }
            // A commit that has already started must either finish or report failure. No Activity reference is retained.
            return withContext(NonCancellable + Dispatchers.IO) {
                try {
                    val persisted = request.bridge.persist(context.applicationContext, checkNotNull(request.server),
                        request.credentialRevision, attempt.provider, credential)
                    oauthCheck(persisted, McpOAuthError.BINDING_MISMATCH)
                    finish(request, McpOAuthAndroidPhase.CONNECTED)
                } catch (failure: Exception) {
                    finish(request, McpOAuthAndroidPhase.FAILED, (failure as? McpOAuthException)?.reason ?: McpOAuthError.STORE_UNAVAILABLE)
                }
            }
        } catch (cancelled: CancellationException) {
            finish(request, McpOAuthAndroidPhase.CANCELLED)
            throw cancelled
        } catch (failure: Exception) {
            return finish(request, McpOAuthAndroidPhase.FAILED, (failure as? McpOAuthException)?.reason ?: McpOAuthError.STORE_UNAVAILABLE)
        }
    }

    /** Cancels discovery/browser wait/token exchange, but does not interrupt an already-started commit. */
    fun cancel(serverId: String? = null, attemptId: String? = null): Boolean {
        val (job, cancelled) = synchronized(lock) {
            val request = pending ?: return false
            if (request.committing || (serverId != null && request.serverId != serverId) ||
                (attemptId != null && request.attemptId != attemptId)) return false
            val result = finish(request, McpOAuthAndroidPhase.CANCELLED)
            request.job to (result.phase == McpOAuthAndroidPhase.CANCELLED)
        }
        job?.cancel()
        return cancelled
    }

    private fun expire(request: Pending) {
        val job = synchronized(lock) {
            if (pending !== request || request.committing) return
            finish(request, McpOAuthAndroidPhase.FAILED, McpOAuthError.EXPIRED_ATTEMPT)
            request.job
        }
        job?.cancel()
    }

    private fun finish(request: Pending, phase: McpOAuthAndroidPhase, error: McpOAuthError? = null): McpOAuthAndroidStatus = synchronized(lock) {
        if (pending === request) {
            val cleanupFailed = try {
                request.consumeCheckpoint()
                false
            } catch (_: McpOAuthException) {
                true
            }
            request.phaseTimer?.invoke(when {
                phase == McpOAuthAndroidPhase.CONNECTED -> RuntimePhaseOutcome.SUCCESS
                phase == McpOAuthAndroidPhase.CANCELLED -> RuntimePhaseOutcome.CANCELLED
                error == McpOAuthError.EXPIRED_ATTEMPT -> RuntimePhaseOutcome.TIMED_OUT
                error == McpOAuthError.AUTHORIZATION_DENIED -> RuntimePhaseOutcome.REJECTED
                else -> RuntimePhaseOutcome.FAILURE
            })
            pending = null
            request.expiry?.cancel()
            runCatching { request.listener?.close() }
            request.listener = null
            if (cleanupFailed) publish(request, McpOAuthAndroidPhase.FAILED, McpOAuthError.STORE_UNAVAILABLE)
            else publish(request, phase, error)
        } else McpOAuthAndroidStatus(phase, request.serverId, error, request.attemptId)
    }

    private fun publish(request: Pending, phase: McpOAuthAndroidPhase, error: McpOAuthError? = null): McpOAuthAndroidStatus =
        McpOAuthAndroidStatus(phase, request.serverId, error, request.attemptId).also { mutableStatus.value = it }

    private fun ignored(error: McpOAuthError) = McpOAuthAndroidStatus(McpOAuthAndroidPhase.FAILED, error = error)

    private inner class Pending(val serverId: String, val attemptId: String, val bridge: McpOAuthRepositoryBridge, val context: Context) {
        var store: McpOAuthPendingStore? = null
        var checkpointed = false
        fun consumeCheckpoint() {
            if (checkpointed) {
                checkNotNull(store).clear()
                checkpointed = false
            }
        }
        var phaseTimer = startTimer?.invoke(context, RuntimePhase.AUTH_DISCOVERY)
        var server: McpServerSetting? = null
        var credentialRevision: String? = null
        var job: Job? = null
        var expiry: Job? = null
        var listener: McpOAuthLoopback? = null
        var attempt: McpOAuthAttempt? = null
        var committing = false
    }
}
