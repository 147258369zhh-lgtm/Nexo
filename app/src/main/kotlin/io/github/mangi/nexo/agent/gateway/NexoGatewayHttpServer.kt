package io.github.mangi.nexo.agent.gateway

import android.content.Context
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.model.completeSuspend
import io.github.mangi.nexo.agent.cloud.CloudApiTransport
import io.github.mangi.nexo.agent.cloud.CloudMediaDownload
import io.github.mangi.nexo.agent.cloud.CloudMediaTools
import io.github.mangi.nexo.agent.cloud.CloudToolContext
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.agent.gateway.allin.AllInProtocol
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.mergeCumulative
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.error
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.parseJson
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.readRequest
import io.github.mangi.nexo.agent.gateway.GatewayHttpWire.sendJson

/** Bounded loopback HTTP ingress for Nexo-configured models. One request per connection. */
internal class NexoGatewayHttpServer(
    private val authorized: (String) -> Boolean,
    private val androidContext: Context? = null,
    private val onFailure: () -> Unit = {},
    private val modelCatalog: () -> List<GatewayModelRoute> = { runBlocking { NexoGatewayModelCatalog.list() } },
    private val requestBuilder: NexoGatewayRequest = NexoGatewayRequest(),
    private val completeProvider: (ProviderRequest, AgentRunController, (ProviderEvent) -> Unit) -> ProviderResponse =
        { request, controller, onEvent ->
            runBlocking { ProviderClientFactory.getClient(request.config).completeSuspend(request, controller, onEvent) }
        },
    private val recordRequest: (GatewayModelRoute, GatewayProtocol, AgentTokenUsage?, Long, Boolean) -> Unit =
        { _, _, _, _, _ -> },
) : AutoCloseable {
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeControllers = ConcurrentHashMap.newKeySet<AgentRunController>()
    private val workers = ThreadPoolExecutor(
        2, 6, 30, TimeUnit.SECONDS, ArrayBlockingQueue(12),
        { task -> Thread(task, "nexo-gateway-request").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val attempts = GatewayAttemptLimit()
    private val connectionSlots = Semaphore(6, true)
    private val modelSlots = Semaphore(4, true)
    @Volatile private var server: ServerSocket? = null

    @Synchronized fun start(port: Int = NexoGatewayHost.PORT, allowLan: Boolean = false): Int {
        check(server == null && !workers.isShutdown)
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
                        try {
                            workers.execute {
                                try { socket.use { handle(it, allowLan) } }
                                catch (_: IOException) { socket.close() }
                                catch (_: Exception) { sendJson(socket, 502, error("upstream_error", "The gateway request failed")) }
                                finally { sockets -= socket; connectionSlots.release() }
                            }
                        } catch (_: RejectedExecutionException) {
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

    private fun handle(socket: Socket, allowLan: Boolean) {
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
                val rows = (modelCatalog() + if (androidContext != null) {
                    runBlocking { NexoGatewayModelCatalog.media() }
                } else emptyList()).distinctBy(GatewayModelRoute::id)
                val data = JSONArray().apply {
                    rows.forEach { route -> put(JSONObject().put("id", route.id).put("object", "model")
                        .put("created", route.model.createdAt / 1000L).put("owned_by", route.provider.name))
                    }
                }
                sendJson(socket, 200, JSONObject().put("object", "list").put("data", data))
            }
            request.method == "POST" && request.path in setOf(
                "/v1/chat/completions", "/v1/responses", "/v1/messages", "/v1/images/generations",
            ) -> {
                if (request.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
                    return sendJson(socket, 415, error("unsupported_media_type", "Content-Type must be application/json"))
                }
                if (!modelSlots.tryAcquire()) return sendJson(socket, 429, error("server_busy", "Gateway is handling its request limit"))
                try {
                    AllInProtocol.validateJson(String(request.body, java.nio.charset.StandardCharsets.UTF_8))
                    val incoming = parseJson(request.body)
                    if (request.path == "/v1/images/generations") {
                        completeImage(socket, incoming, controller = AgentRunController())
                        return
                    }
                    val protocol = when (request.path) {
                        "/v1/responses" -> GatewayProtocol.RESPONSES
                        "/v1/messages" -> GatewayProtocol.MESSAGES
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
                    val stream = payload.opt("stream") == true
                    val providerRequest = requestBuilder.build(payload, route)
                    val controller = AgentRunController()
                    activeControllers += controller
                    val binding = controller.register { runCatching { socket.close() } }
                    try {
                        if (stream) NexoGatewayStreaming { current, owner, onEvent ->
                            executeProvider(route, protocol, current, owner, onEvent)
                        }.serve(socket, payload, providerRequest, controller, protocol)
                        else complete(socket, payload, route, providerRequest, controller, protocol)
                    } finally {
                        binding.close()
                        controller.cancel()
                        activeControllers -= controller
                    }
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

    private fun complete(
        socket: Socket,
        body: JSONObject,
        route: GatewayModelRoute,
        request: ProviderRequest,
        controller: AgentRunController,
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

    private fun completeImage(socket: Socket, body: JSONObject, controller: AgentRunController) {
        val captured = mutableListOf<Pair<String, ByteArray>>()
        try {
            val requested = body.optString("model").trim()
            val routes = runBlocking { NexoGatewayModelCatalog.media() }
            val route = NexoGatewayModelCatalog.resolve(requested, routes)
                ?: throw GatewayRequestException(404, "model_not_found", "Image model is not enabled or is ambiguous")
            val imageArgs = JSONObject(body.toString()).apply {
                put("operation", "image_generate")
                put("provider_id", route.provider.id)
                put("model", route.model.modelId)
                put("request_id", optString("request_id").ifBlank { "gateway-${java.util.UUID.randomUUID()}" })
            }
            val context = androidContext ?: throw GatewayRequestException(501, "unsupported_capability", "Image gateway is unavailable in this test host")
            val config = runBlocking { CloudToolsSettingsRepository.resolveRuntimeConfig(context) }
            val result = runBlocking {
                CloudMediaTools.executeConfigured(
                    CloudToolContext(
                        androidContext = context,
                        controller = controller,
                        resolveInput = { throw IllegalArgumentException("Image references are not accepted by this endpoint") },
                        saveOutput = { name, mime, bytes ->
                            captured += mime to bytes.copyOf()
                            JSONObject().put("ok", true).put("label", name).put("mime_type", mime)
                        },
                        scopeKey = "gateway-image",
                    ),
                    imageArgs,
                    config,
                    transport = CloudApiTransport(),
                    downloader = CloudMediaDownload(),
                )
            }
            if (!result.optBoolean("ok", false)) {
                sendJson(socket, 502, error("image_upstream_error", result.optString("error").ifBlank { "Image generation failed" }))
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
            controller.cancel()
        }
    }

    private fun executeProvider(
        route: GatewayModelRoute,
        protocol: GatewayProtocol,
        request: ProviderRequest,
        controller: AgentRunController,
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
            } catch (failure: Exception) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                    "Gateway request metrics could not be saved (${failure.javaClass.simpleName})",
                )
            }
        }
    }

    @Synchronized override fun close() {
        val current = server
        server = null
        runCatching { current?.close() }
        sockets.forEach { runCatching { it.close() } }
        activeControllers.forEach { runCatching { it.cancel() } }
        workers.shutdownNow()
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
