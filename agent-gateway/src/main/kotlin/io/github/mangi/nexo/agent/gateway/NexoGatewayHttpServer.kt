package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.error
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.parseJson
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.readRequest
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.sendJson
import io.github.mangi.nexo.agent.gateway.allin.AllInProtocol
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.AgentModelContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.mergeCumulative
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

const val DEFAULT_GATEWAY_PORT = 3425

data class GatewayImageResult(
    val ok: Boolean,
    val images: List<Pair<String, ByteArray>> = emptyList(),
    val error: String? = null,
)

/** Bounded loopback HTTP ingress for Nexo-configured models. One request per connection. */
class NexoGatewayHttpServer(
    private val authorized: (String) -> Boolean,
    private val onFailure: () -> Unit = {},
    private val modelCatalog: suspend () -> List<GatewayModelRoute>,
    private val mediaCatalog: suspend () -> List<GatewayModelRoute> = { emptyList() },
    private val requestBuilder: NexoGatewayRequest,
    private val completeProvider: suspend (ProviderRequest, ModelCallControl, (ProviderEvent) -> Unit) -> ProviderResponse,
    private val generateImage: (suspend (JSONObject, GatewayModelRoute, ModelCallControl) -> GatewayImageResult)? = null,
    private val createCallControl: () -> ModelCallControl = { SimpleModelCallControl() },
    private val recordRequest: (GatewayModelRoute, GatewayProtocol, AgentTokenUsage?, Long, Boolean) -> Unit =
        { _, _, _, _, _ -> },
    private val onMetricsError: (Exception) -> Unit = {},
    parentJob: Job? = null,
    private val heartbeatIntervalMs: Long = 15_000,
) : AutoCloseable {
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeControllers = ConcurrentHashMap.newKeySet<ModelCallControl>()
    private val lifetime = SupervisorJob(parentJob)
    private val workers = object : CoroutineScope {
        override val coroutineContext = lifetime + Dispatchers.IO
    }
    private val attempts = GatewayAttemptLimit()
    private val connectionSlots = Semaphore(6, true)
    private val modelSlots = Semaphore(4, true)
    @Volatile private var server: ServerSocket? = null

    @Synchronized fun start(port: Int = DEFAULT_GATEWAY_PORT, allowLan: Boolean = false): Int {
        check(server == null && lifetime.isActive)
        val listener = ServerSocket()
        try {
            listener.reuseAddress = false
            val bindAddress = if (allowLan) "0.0.0.0" else "127.0.0.1"
            listener.bind(InetSocketAddress(InetAddress.getByName(bindAddress), port), 16)
            server = listener
            kotlin.concurrent.thread(name = "nexo-gateway-listener", isDaemon = true) {
                try {
                    while (!listener.isClosed) {
                        val socket = listener.accept()
                        if (!connectionSlots.tryAcquire()) {
                            runCatching { socket.close() }
                            continue
                        }
                        sockets += socket
                        workers.launch {
                            try {
                                handle(socket, allowLan)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: IOException) {
                                // A disconnected peer cannot accept an error response.
                                socket.close()
                            } catch (_: Exception) {
                                if (!socket.isClosed) try {
                                    sendJson(socket, 502, error("upstream_error", "The gateway request failed"))
                                } catch (_: IOException) {
                                    socket.close()
                                }
                            }
                        }.invokeOnCompletion {
                            // Also runs if close races with dispatch before the body starts.
                            sockets -= socket
                            connectionSlots.release()
                            runCatching { socket.close() }.onFailure { onFailure() }
                        }
                    }
                } catch (_: IOException) {
                    if (!listener.isClosed) onFailure()
                }
            }
            return listener.localPort
        } catch (failure: Exception) {
            listener.close()
            throw failure
        }
    }

    private suspend fun handle(socket: Socket, allowLan: Boolean) {
        socket.soTimeout = 5_000
        val request = readRequest(socket, allowLan) ?: return
        if (!request.path.startsWith("/v1/")) return sendJson(socket, 404, error("not_found", "Unknown endpoint"))
        val source = socket.inetAddress.hostAddress.orEmpty()
        if (attempts.blocked(source)) return sendJson(socket, 429, error("rate_limited", "Too many authentication failures"))
        val key = request.headers["authorization"]?.let { value ->
            if (value.startsWith("Bearer ", ignoreCase = true)) value.substring(7).trim() else ""
        }.orEmpty().ifBlank { request.headers["x-api-key"].orEmpty() }
        if (key.isBlank() || !authorized(key)) {
            attempts.failed(source)
            return sendJson(socket, 401, error("authentication_error", "Invalid gateway key"), mapOf("WWW-Authenticate" to "Bearer"))
        }
        attempts.succeeded(source)
        when {
            request.method == "GET" && request.path == "/v1/models" -> {
                val rows = (modelCatalog() + if (generateImage != null) mediaCatalog() else emptyList())
                    .distinctBy(GatewayModelRoute::id)
                val data = JSONArray().apply {
                    rows.forEach { route ->
                        put(
                            JSONObject()
                                .put("id", route.id)
                                .put("object", "model")
                                .put("created", route.createdAt / 1000L)
                                .put("owned_by", route.providerName),
                        )
                    }
                }
                sendJson(socket, 200, JSONObject().put("object", "list").put("data", data))
            }
            request.method == "POST" && request.path in setOf(
                "/v1/chat/completions", "/v1/responses", "/v1/messages", "/v1/messages/count_tokens", "/v1/images/generations",
            ) -> {
                if (request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
                    return sendJson(socket, 415, error("unsupported_media_type", "Content-Type must be application/json"))
                }
                if (!modelSlots.tryAcquire()) return sendJson(socket, 429, error("server_busy", "Gateway is handling its request limit"))
                try {
                    AllInProtocol.validateJson(String(request.body, java.nio.charset.StandardCharsets.UTF_8))
                    val incoming = parseJson(request.body)
                    if (request.path == "/v1/images/generations") {
                        completeImage(socket, incoming, controller = createCallControl())
                        return
                    }
                    val protocol = when (request.path) {
                        "/v1/responses" -> GatewayProtocol.RESPONSES
                        "/v1/messages", "/v1/messages/count_tokens" -> GatewayProtocol.MESSAGES
                        else -> GatewayProtocol.CHAT
                    }
                    val translated = when (protocol) {
                        GatewayProtocol.RESPONSES -> JSONObject(AllInProtocol.responsesToChat(incoming.toString()))
                        GatewayProtocol.MESSAGES -> JSONObject(AllInProtocol.messagesToChat(incoming.toString()))
                        GatewayProtocol.CHAT -> incoming
                    }
                    val payload = JSONObject(AllInProtocol.normalizeChatRequest(translated.toString()))
                    val routes = modelCatalog()
                    val route = NexoGatewayModelCatalog.resolve(payload.optString("model"), routes)
                        ?: throw GatewayRequestException(404, "model_not_found", "Model is not enabled or is ambiguous")
                    val messages = payload.optJSONArray("messages")
                    if (messages == null || messages.length() !in 1..512) {
                        throw GatewayRequestException(400, "invalid_request_error", "messages must contain 1 to 512 items")
                    }
                    if (request.path == "/v1/messages/count_tokens") {
                        val tools = payload.optJSONArray("tools")
                        val estimate = AgentModelContextBudgetPolicy.estimateMessages(messages) +
                            (tools?.let { AgentModelContextBudgetPolicy.estimateTextTokens(it.toString()) } ?: 0)
                        sendJson(socket, 200, JSONObject().put("input_tokens", estimate.coerceAtLeast(1)))
                        return
                    }
                    val stream = payload.opt("stream") == true
                    val providerRequest = requestBuilder.build(payload, route)
                    val controller = createCallControl()
                    activeControllers += controller
                    val binding = controller.registerCancel { runCatching { socket.close() } }
                    try {
                        if (stream) NexoGatewayStreaming({ current, owner, onEvent ->
                            executeProvider(route, protocol, current, owner, onEvent)
                        }, heartbeatIntervalMs).serve(socket, payload, providerRequest, controller, protocol)
                        else complete(socket, payload, route, providerRequest, controller, protocol)
                    } finally {
                        binding.close()
                        controller.cancel()
                        activeControllers -= controller
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: GatewayRequestException) {
                    sendJson(socket, failure.status, error(failure.type, failure.message ?: "Invalid request"))
                } catch (_: IllegalArgumentException) {
                    sendJson(socket, 400, error("invalid_request_error", "Request is invalid or contains unsupported fields"))
                } catch (_: Exception) {
                    sendJson(socket, 502, error("upstream_error", "The selected provider request failed"))
                } finally {
                    modelSlots.release()
                }
            }
            else -> sendJson(socket, if (request.method in setOf("GET", "POST")) 404 else 405,
                error("not_found", "Unknown endpoint"))
        }
    }

    private suspend fun complete(
        socket: Socket,
        body: JSONObject,
        route: GatewayModelRoute,
        request: ProviderRequest,
        controller: ModelCallControl,
        protocol: GatewayProtocol,
    ) {
        var usage: AgentTokenUsage? = null
        val response = executeProvider(route, protocol, request, controller) { event ->
            if (event is ProviderEvent.Usage) usage = event.usage
        }
        val assistant = response.assistantMessage
        val choice = JSONObject().put("index", 0).put("message", JSONObject(assistant.toString()).apply { remove("finish_reason") })
            .put("finish_reason", response.openAiFinishReason())
        val result = JSONObject().put("id", "chatcmpl-${request.requestId}")
            .put("object", "chat.completion").put("created", System.currentTimeMillis() / 1000L)
            .put("model", body.optString("model")).put("choices", JSONArray().put(choice))
            .put("usage", usage?.let(::gatewayUsageJson) ?: JSONObject.NULL)
        val adapted = when (protocol) {
            GatewayProtocol.CHAT -> result
            GatewayProtocol.RESPONSES -> JSONObject(AllInProtocol.response(result.toString(), body.optString("model"), false))
            GatewayProtocol.MESSAGES -> JSONObject(AllInProtocol.response(result.toString(), body.optString("model"), true))
        }
        sendJson(socket, 200, adapted)
    }

    private suspend fun completeImage(socket: Socket, body: JSONObject, controller: ModelCallControl) {
        val captured = mutableListOf<Pair<String, ByteArray>>()
        activeControllers += controller
        val binding = controller.registerCancel { runCatching { socket.close() } }
        try {
            val generator = generateImage
                ?: throw GatewayRequestException(501, "unsupported_capability", "Image gateway is unavailable in this test host")
            val requested = body.optString("model").trim()
            val routes = mediaCatalog()
            val route = NexoGatewayModelCatalog.resolve(requested, routes)
                ?: throw GatewayRequestException(404, "model_not_found", "Image model is not enabled or is ambiguous")
            val imageArgs = JSONObject(body.toString()).apply {
                put("operation", "image_generate")
                put("provider_id", route.providerId)
                put("model", route.modelId)
                put("request_id", optString("request_id").ifBlank { "gateway-${java.util.UUID.randomUUID()}" })
            }
            val result = generator(imageArgs, route, controller)
            captured += result.images
            if (!result.ok) {
                sendJson(socket, 502, error("image_upstream_error", result.error.orEmpty().ifBlank { "Image generation failed" }))
                return
            }
            val data = JSONArray().apply {
                captured.forEach { (mime, bytes) ->
                    put(JSONObject().put("b64_json", java.util.Base64.getEncoder().encodeToString(bytes)).put("mime_type", mime))
                }
            }
            sendJson(socket, 200, JSONObject().put("created", System.currentTimeMillis() / 1000L).put("data", data))
        } finally {
            captured.forEach { it.second.fill(0) }
            binding.close()
            controller.cancel()
            activeControllers -= controller
        }
    }

    private suspend fun executeProvider(
        route: GatewayModelRoute,
        protocol: GatewayProtocol,
        request: ProviderRequest,
        controller: ModelCallControl,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val startedAt = System.nanoTime()
        var usage: AgentTokenUsage? = null
        var succeeded = false
        try {
            val response = completeProvider(request, controller) { event ->
                if (event is ProviderEvent.Usage) usage = usage?.mergeCumulative(event.usage) ?: event.usage
                onEvent(event)
            }
            succeeded = true
            return response
        } finally {
            val durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt).coerceAtLeast(1)
            try {
                recordRequest(route, protocol, usage, durationMs, succeeded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onMetricsError(failure)
            }
        }
    }

    @Synchronized override fun close() {
        val current = server
        server = null
        runCatching { current?.close() }
        sockets.forEach { runCatching { it.close() } }
        activeControllers.forEach { runCatching { it.cancel() } }
        lifetime.cancel()
    }
}

private class GatewayAttemptLimit(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val failed = linkedMapOf<String, Pair<Long, Int>>()
    @Synchronized fun blocked(source: String): Boolean {
        failed.entries.removeAll { now() - it.value.first >= 60_000 }
        return (failed[source]?.second ?: 0) >= 8
    }
    @Synchronized fun failed(source: String) {
        if (source !in failed && failed.size >= 128) failed.remove(failed.keys.first())
        val (start, count) = failed[source] ?: (now() to 0)
        failed[source] = start to count + 1
    }
    @Synchronized fun succeeded(source: String) { failed.remove(source) }
}
