package io.github.mangi.nexo.fork.a2a

import android.util.Log
import io.github.mangi.nexo.agent.model.ConversationMessage
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/** A small HTTP/1.1 host for the A2A JSON-RPC binding. */
class A2AInboundEngine(
    private val port: Int,
    private val bearerTokenProvider: () -> String,
    private val tasks: A2AInboundTaskHandler,
    private val bindAddress: String = DEFAULT_BIND_ADDRESS,
    private val advertisedEndpointProvider: () -> String? = { null },
    private val accessProvider: (String) -> A2AToolAccess = { A2AToolAccess.readOnly(it) },
    private val peerObserver: (String) -> Unit = {},
    private val replayGuard: A2AReplayGuard = A2AReplayGuard(),
    private val requireReplayProtection: () -> Boolean = {
        advertisedEndpointProvider() != null || bindAddress != DEFAULT_BIND_ADDRESS
    },
    private val allowLanClients: Boolean = bindAddress != DEFAULT_BIND_ADDRESS,
    private val additionalTokensProvider: () -> List<String> = { emptyList() },
    private val fallbackHostProvider: () -> String? = { null },
) {
    /** Test and legacy-compatible constructor for a synchronous message-only endpoint. */
    constructor(
        port: Int,
        bearerTokenProvider: () -> String,
        complete: (prompt: String, history: List<ConversationMessage>) -> String,
    ) : this(
        port = port,
        bearerTokenProvider = bearerTokenProvider,
        tasks = LegacyA2AInboundMessageHandler(complete),
    )
    private val protocol = A2AInboundProtocol(port, advertisedEndpointProvider, fallbackHostProvider)
    private val running = AtomicBoolean(false)
    private val admittedConnections = AtomicInteger(0)
    private val concurrencySlots = Semaphore(MAX_CLIENTS)
    private val activeSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    private val engineExceptionHandler = CoroutineExceptionHandler { _, failure ->
        warn("Uncaught A2A coroutine failure", failure)
    }
    @Volatile
    private var engineScope: CoroutineScope = newEngineScope()
    @Volatile
    private var recoveryDeferred: Deferred<Int>? = null
    @Volatile
    private var serverSocket: ServerSocket? = null

    private fun newEngineScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + engineExceptionHandler)

    @Synchronized
    private fun beginStart(): CoroutineScope {
        check(running.compareAndSet(false, true)) { "A2A inbound server is already running" }
        return newEngineScope().also { scope ->
            engineScope = scope
            recoveryDeferred = null
        }
    }

    suspend fun startSuspend() {
        val scope = beginStart()
        try {
            val recovery = scope.async { tasks.recoverPendingTasks() }
            recovery.await()
            bindAndAccept(scope)
        } catch (failure: Throwable) {
            abortStart(scope, failure)
            throw failure
        }
    }

    @Synchronized
    fun start() {
        val scope = beginStart()
        try {
            recoveryDeferred = scope.async { tasks.recoverPendingTasks() }
            bindAndAccept(scope)
        } catch (failure: Throwable) {
            abortStart(scope, failure)
            throw failure
        }
    }

    @Synchronized
    private fun abortStart(scope: CoroutineScope, failure: Throwable) {
        if (engineScope === scope) runCatching { stop() }.onFailure(failure::addSuppressed)
    }

    @Synchronized
    private fun bindAndAccept(scope: CoroutineScope) {
        if (scope !== engineScope || !running.get()) throw CancellationException("Endpoint stopped during startup")
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(bindAddress, port), MAX_BACKLOG)
            serverSocket = socket
            Thread({ acceptLoop(socket, scope) }, "nexo-a2a-accept").apply {
                isDaemon = true
                start()
            }
        } catch (failure: Throwable) {
            runCatching { socket.close() }.onFailure(failure::addSuppressed)
            throw failure
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        recoveryDeferred = null
        closeActiveSockets(activeSockets)
        engineScope.cancel()
        tasks.close()
    }

    private fun acceptLoop(socket: ServerSocket, scope: CoroutineScope) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                continue
            }
            val admitted = admittedConnections.incrementAndGet()
            if (!running.get() || engineScope !== scope) {
                admittedConnections.decrementAndGet()
                client.closeQuietly()
                break
            }
            if (admitted > MAX_ADMITTED_CLIENTS) {
                admittedConnections.decrementAndGet()
                rejectBusy(client)
                continue
            }
            activeSockets.add(client)
            if (!running.get() || engineScope !== scope) {
                activeSockets.remove(client)
                admittedConnections.decrementAndGet()
                client.closeQuietly()
                break
            }
            val launched = runCatching {
                scope.launch(Dispatchers.IO) {
                    try {
                        concurrencySlots.withPermit {
                            handle(client)
                        }
                    } catch (cancelled: CancellationException) {
                        client.closeQuietly()
                        throw cancelled
                    } catch (failure: Throwable) {
                        warn("A2A connection closed after failure", failure)
                    }
                }.also { job ->
                    job.invokeOnCompletion {
                        activeSockets.remove(client)
                        client.closeQuietly()
                        admittedConnections.decrementAndGet()
                    }
                }
            }.getOrNull()
            if (launched == null) {
                activeSockets.remove(client)
                admittedConnections.decrementAndGet()
                rejectBusy(client)
            }
        }
    }

    private fun rejectBusy(client: Socket) {
        try {
            client.use {
                protocol.writeResponse(it, 429, protocol.errorResponse(null, -32029, "Too many concurrent A2A requests"))
            }
        } catch (failure: java.io.IOException) {
            warn("A2A busy response could not be delivered", failure)
        }
    }

    private suspend fun awaitRecovery() {
        recoveryDeferred?.await()
    }

    private suspend fun handle(socket: Socket) {
        try {
            if (!isAllowedClientAddress(socket.inetAddress, allowLanClients)) {
                socket.closeQuietly()
                return
            }
            socket.use { connection ->
                connection.soTimeout = READ_TIMEOUT_MS
            val input = BufferedInputStream(connection.getInputStream())
            val requestLine = protocol.readAsciiLine(input)
                ?: return@use protocol.writeResponse(connection, 400, protocol.errorResponse(null, -32600, "Missing request line"))
            val requestParts = requestLine.split(' ', limit = 3)
            if (requestParts.size != 3) {
                return@use protocol.writeResponse(connection, 400, protocol.errorResponse(null, -32600, "Malformed request line"))
            }
            val method = requestParts[0].uppercase()
            val path = requestParts[1].substringBefore('?')
            val headers = protocol.readHeaders(input)
                ?: return@use protocol.writeResponse(connection, 431, protocol.errorResponse(null, -32600, "Headers too large"))
            val body = protocol.readBody(input, headers["content-length"]?.toIntOrNull())
                ?: return@use protocol.writeResponse(connection, 413, protocol.errorResponse(null, -32600, "Request body too large"))
            val origin = headers["origin"]

            if (method == "OPTIONS") {
                return@use protocol.writeResponse(connection, 204, "", contentType = null, origin = origin)
            }
            if (method == "GET" && path in AGENT_CARD_PATHS) {
                return@use protocol.writeResponse(
                    connection,
                    200,
                    protocol.agentCardJson(requestHost = headers["host"]),
                    origin = origin,
                )
            }
            if (method != "POST" || path !in RPC_PATHS) {
                return@use protocol.writeResponse(connection, 404, protocol.errorResponse(null, -32601, "Not found"), origin = origin)
            }
            val requestedVersion = headers["a2a-version"]?.trim()
            if (requestedVersion != null && requestedVersion != A2A_PROTOCOL_VERSION) {
                return@use protocol.writeResponse(
                    connection,
                    400,
                    protocol.errorResponse(
                        null,
                        -32003,
                        "Unsupported A2A version: $requestedVersion; expected $A2A_PROTOCOL_VERSION",
                    ),
                    origin = origin,
                )
            }
            val peerId = authenticatedPeer(headers["authorization"])
            if (peerId == null) {
                return@use protocol.writeResponse(
                    connection,
                    401,
                    protocol.errorResponse(null, -32001, "Bearer token required"),
                    origin = origin,
                    extraHeaders = mapOf("WWW-Authenticate" to "Bearer"),
                )
            }
            val replayCheck = replayGuard.validate(
                peerId = peerId,
                timestampHeader = headers[A2AReplayGuard.HEADER_TIMESTAMP.lowercase()],
                nonceHeader = headers[A2AReplayGuard.HEADER_NONCE.lowercase()],
                requireHeaders = requireReplayProtection(),
            )
            if (replayCheck is A2AReplayGuard.ReplayCheckResult.Rejected) {
                return@use protocol.writeResponse(
                    connection,
                    401,
                    protocol.errorResponse(null, -32002, "${replayCheck.code}: ${replayCheck.message}"),
                    origin = origin,
                )
            }
            // A display header is not an authenticated node identity. Authority remains strictly
            // bound to the authenticated credential (default or per-peer Bearer token).
            val access = accessProvider(peerId)
            peerObserver(peerId)
            awaitRecovery()

            val rawBody = body.toString(Charsets.UTF_8)
            val requestId = protocol.extractRpcId(rawBody)
            val requestMethod = runCatching {
                protocol.canonicalRpcMethod(A2A_JSON.decodeFromString<A2AJsonRpcRequest>(rawBody).method)
            }.getOrNull()
            if (requestMethod == "SendStreamingMessage" || requestMethod == "SubscribeToTask") {
                handleStreamingRpc(connection, rawBody, origin, access)
                return@use
            }
            val response = try {
                handleRpc(rawBody, access)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                protocol.errorResponse(requestId, -32603, "A2A request failed")
            }
                protocol.writeResponse(connection, 200, response, origin = origin)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // A peer closing early is a connection-local event. It must never escape the worker
            // or be mistaken for a process-wide service failure.
            warn("A2A peer connection ended before a response was delivered", failure)
        }
    }

    private suspend fun handleRpc(raw: String, access: A2AToolAccess): String {
        val request = runCatching { A2A_JSON.decodeFromString<A2AJsonRpcRequest>(raw) }
            .getOrElse { return protocol.errorResponse(null, -32700, "Invalid JSON-RPC") }
        if (request.jsonrpc != "2.0") return protocol.errorResponse(request.id, -32600, "Invalid JSON-RPC version")
        return when (protocol.canonicalRpcMethod(request.method)) {
            "SendMessage" -> handleSendMessage(request, access)
            "GetTask" -> handleGetTask(request, access)
            "CancelTask" -> handleCancelTask(request, access)
            "SendStreamingMessage", "SubscribeToTask" ->
                protocol.errorResponse(request.id, -32601, "Streaming must use text/event-stream")
            else -> protocol.errorResponse(request.id, -32601, "Method not found: ${request.method}")
        }
    }

    private suspend fun handleSendMessage(request: A2AJsonRpcRequest, access: A2AToolAccess): String {
        val params = runCatching {
            A2A_JSON.decodeFromJsonElement<A2ASendMessageRequest>(request.params)
        }.getOrElse { return protocol.errorResponse(request.id, -32602, "Invalid params") }
        val response = try {
            tasks.sendMessage(params, access)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return protocol.errorResponse(request.id, -32603, "A2A request failed")
        }
        val result = A2A_JSON.encodeToJsonElement(response).toJsonObject()
        return A2A_JSON.encodeToString(A2AJsonRpcResponse(id = request.id, result = result))
    }

    private suspend fun handleGetTask(request: A2AJsonRpcRequest, access: A2AToolAccess): String {
        if (!tasks.persistentTasks) return protocol.errorResponse(request.id, -32601, "GetTask is unavailable")
        val params = runCatching {
            A2A_JSON.decodeFromJsonElement<A2AGetTaskRequest>(request.params)
        }.getOrElse { return protocol.errorResponse(request.id, -32602, "Invalid params") }
        val task = try {
            tasks.authorizeTask(params.id, access.peerId)
            tasks.getTask(params.id, params.historyLength)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return protocol.errorResponse(request.id, -32602, "Unknown task")
        }
        val result = A2A_JSON.encodeToJsonElement(task).toJsonObject()
        return A2A_JSON.encodeToString(A2AJsonRpcResponse(id = request.id, result = result))
    }

    private suspend fun handleCancelTask(request: A2AJsonRpcRequest, access: A2AToolAccess): String {
        if (!tasks.persistentTasks) return protocol.errorResponse(request.id, -32601, "CancelTask is unavailable")
        val params = runCatching {
            A2A_JSON.decodeFromJsonElement<A2ACancelTaskRequest>(request.params)
        }.getOrElse { return protocol.errorResponse(request.id, -32602, "Invalid params") }
        val task = try {
            tasks.authorizeTask(params.id, access.peerId)
            tasks.cancelTask(params.id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return protocol.errorResponse(request.id, -32602, "Unknown task")
        }
        val result = A2A_JSON.encodeToJsonElement(task).toJsonObject()
        return A2A_JSON.encodeToString(A2AJsonRpcResponse(id = request.id, result = result))
    }

    private suspend fun handleStreamingRpc(
        socket: Socket,
        raw: String,
        origin: String?,
        access: A2AToolAccess,
    ) {
        val request = runCatching { A2A_JSON.decodeFromString<A2AJsonRpcRequest>(raw) }.getOrElse {
            protocol.writeResponse(socket, 200, protocol.errorResponse(null, -32700, "Invalid JSON-RPC"), origin = origin)
            return
        }
        if (request.jsonrpc != "2.0") {
            protocol.writeResponse(socket, 200, protocol.errorResponse(request.id, -32600, "Invalid JSON-RPC version"), origin = origin)
            return
        }
        checkPeerActive(access.peerId)
        val output = socket.getOutputStream().buffered()
        protocol.writeEventStreamHeaders(output, origin)
        try {
            when (protocol.canonicalRpcMethod(request.method)) {
                "SendStreamingMessage" -> {
                    val params = A2A_JSON.decodeFromJsonElement<A2ASendMessageRequest>(request.params)
                    val configuration = (params.configuration ?: A2ASendMessageConfiguration())
                        .copy(returnImmediately = true)
                    val response = tasks.sendMessage(params.copy(configuration = configuration), access)
                    val task = response.task
                    if (task != null) {
                        streamTask(output, request.id, task, access.peerId)
                    } else {
                        val result = A2A_JSON.encodeToJsonElement(response).toJsonObject()
                        protocol.writeSseEvent(output, A2A_JSON.encodeToString(A2AJsonRpcResponse(id = request.id, result = result)))
                    }
                }
                "SubscribeToTask" -> {
                    if (!tasks.persistentTasks) error("SubscribeToTask is unavailable")
                    val params = A2A_JSON.decodeFromJsonElement<A2AGetTaskRequest>(request.params)
                    tasks.authorizeTask(params.id, access.peerId)
                    streamTask(output, request.id, tasks.getTask(params.id, params.historyLength), access.peerId)
                }
                else -> error("Unsupported streaming method")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val error = protocol.errorResponse(request.id, -32603, if (failure is PeerRevoked) "A2A credential revoked" else "A2A stream failed")
            runCatching { protocol.writeSseEvent(output, error) }
        }
        runCatching { output.flush() }
    }

    private suspend fun streamTask(
        output: java.io.BufferedOutputStream,
        requestId: String,
        initialTask: A2ATask,
        peerId: String,
    ) {
        var task = initialTask
        checkPeerActive(peerId)
        writeTaskEvent(output, requestId, task)
        var lastSignature = task.streamSignature()
        val deadline = System.nanoTime() + STREAM_TIMEOUT_MS * 1_000_000L
        while (!task.status.state.isTerminal && !task.status.state.isInterrupted) {
            if (System.nanoTime() >= deadline) {
                error("A2A stream timed out while waiting for task completion")
            }
            delay(STREAM_POLL_INTERVAL_MS)
            checkPeerActive(peerId)
            tasks.authorizeTask(task.id, peerId)
            task = tasks.getTask(task.id, historyLength = null)
            checkPeerActive(peerId)
            val signature = task.streamSignature()
            if (signature == lastSignature) continue
            lastSignature = signature
            val update = A2ATaskStatusUpdateEvent(
                taskId = task.id,
                contextId = task.contextId ?: task.id,
                status = task.status,
            )
            val result = A2A_JSON.encodeToJsonElement(A2AStreamResponse(statusUpdate = update)).toJsonObject()
            protocol.writeSseEvent(output, A2A_JSON.encodeToString(A2AJsonRpcResponse(id = requestId, result = result)))
        }
        checkPeerActive(peerId)
        if (task != initialTask) writeTaskEvent(output, requestId, task)
    }

    private fun writeTaskEvent(output: java.io.BufferedOutputStream, requestId: String, task: A2ATask) {
        val result = A2A_JSON.encodeToJsonElement(A2AStreamResponse(task = task)).toJsonObject()
        protocol.writeSseEvent(output, A2A_JSON.encodeToString(A2AJsonRpcResponse(id = requestId, result = result)))
    }

    private fun A2ATask.streamSignature(): String =
        "${status.state}:${status.message?.messageId}:${artifacts.size}:${history.size}"

    private fun activeTokens(): List<String> = buildList {
        bearerTokenProvider().trim().takeIf(String::isNotEmpty)?.let(::add)
        additionalTokensProvider().forEach { candidate ->
            candidate.trim().takeIf(String::isNotEmpty)?.let(::add)
        }
    }

    private fun authenticatedPeer(header: String?): String? {
        val candidates = activeTokens()
        if (candidates.isEmpty()) return null
        val supplied = header?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(' ')?.trim().orEmpty()
        if (supplied.isEmpty()) return null
        val suppliedBytes = supplied.toByteArray(Charsets.UTF_8)
        var matchedToken: String? = null
        for (expected in candidates) {
            if (java.security.MessageDigest.isEqual(suppliedBytes, expected.toByteArray(Charsets.UTF_8))) {
                matchedToken = expected
            }
        }
        return matchedToken?.let(A2AAccessPolicyStore::tokenPeerId)
    }

    private class PeerRevoked : IllegalStateException("A2A credential revoked")

    private fun checkPeerActive(peerId: String) {
        val active = activeTokens().any { A2AAccessPolicyStore.tokenPeerId(it) == peerId }
        if (!active) throw PeerRevoked()
    }

    companion object {
        private const val DEFAULT_BIND_ADDRESS = A2ABindAddress
        private const val MAX_CLIENTS = 4
        private const val MAX_QUEUED_CLIENTS = 16
        private const val MAX_ADMITTED_CLIENTS = MAX_CLIENTS + MAX_QUEUED_CLIENTS
        private const val MAX_BACKLOG = 32
        private const val READ_TIMEOUT_MS = 10_000
        private const val STREAM_POLL_INTERVAL_MS = 250L
        private const val STREAM_TIMEOUT_MS = 120_000L
        private const val LOG_TAG = "NexoA2AInbound"
        private val AGENT_CARD_PATHS = setOf("/.well-known/agent-card.json", "/.well-known/agent.json")
        private val RPC_PATHS = setOf("/", "/a2a")

        private fun kotlinx.serialization.json.JsonElement.toJsonObject(): JsonObject =
            this as JsonObject

        private fun warn(message: String, failure: Throwable) {
            runCatching { Log.w(LOG_TAG, message, failure) }
        }
    }
}

internal fun isAllowedClientAddress(address: InetAddress, allowLanClients: Boolean): Boolean {
    if (address.isLoopbackAddress) return true
    if (!allowLanClients) return false
    return address.isSiteLocalAddress ||
        address.isLinkLocalAddress ||
        address.isA2ALanAddress() ||
        address.isA2ATailnetAddress()
}

// Completion callbacks can remove the last socket between a size check and next().
// The concurrent set's iterator is safe while they drain. Do not take a size-based copy.
internal fun closeActiveSockets(sockets: MutableSet<Socket>) {
    for (socket in sockets) socket.closeQuietly()
    sockets.clear()
}

private fun Socket.closeQuietly() {
    runCatching(::close)
}
