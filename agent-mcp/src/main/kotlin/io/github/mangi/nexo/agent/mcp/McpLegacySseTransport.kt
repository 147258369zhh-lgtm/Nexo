package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.agent.capability.withSingleHttpDispatch
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject

/**
 * MCP 2024-11-05 Legacy HTTP+SSE transport:
 * 1. Opens `GET <sseUrl>` with `Accept: text/event-stream`
 * 2. Waits for `event: endpoint` to resolve the same-origin session message URL
 * 3. Sends JSON-RPC requests/notifications via `POST <messageUrl>` and matches responses on the SSE stream
 */
internal class McpLegacySseTransport(
    private val httpClient: OkHttpClient,
    private val authorization: McpHttpAuthorization,
    private val protectedEndpoint: Boolean,
    private val elicitation: ((JSONObject) -> JSONObject)? = null,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
) : AutoCloseable {
    private val streamClient = httpClient.newBuilder()
        .readTimeout(0, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()
    private val closed = AtomicBoolean(false)
    private val endpointFuture = CompletableFuture<HttpUrl>()
    private val pendingResponses = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    @Volatile
    private var sseCall: Call? = null
    @Volatile
    private var activePostCall: Call? = null
    @Volatile
    private var readerThread: Thread? = null
    @Volatile
    private var messageEndpoint: HttpUrl? = null

    fun connect(): HttpUrl {
        check(!closed.get()) { "MCP SSE 客户端已关闭" }
        messageEndpoint?.let { return it }
        startReader()
        return try {
            endpointFuture.get(connectTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            close()
            throw SocketTimeoutException("MCP SSE 握手超时，未收到 endpoint 事件")
        } catch (interrupted: InterruptedException) {
            close()
            Thread.currentThread().interrupt()
            throw InterruptedIOException("MCP SSE 握手已中断")
        } catch (execution: ExecutionException) {
            close()
            val cause = execution.cause
            when (cause) {
                is McpHttpStatusException -> throw cause
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException("MCP SSE 连接失败", cause)
            }
        }
    }

    fun request(
        id: Long,
        body: JSONObject,
        protocolVersion: String,
        singleDispatch: Boolean = false,
        maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    ): JSONObject {
        check(!closed.get()) { "MCP SSE 客户端已关闭" }
        val target = messageEndpoint ?: connect()
        val idKey = id.toString()
        val future = CompletableFuture<JSONObject>()
        pendingResponses[idKey] = future
        try {
            val baseRequest = authorization.applyTo(
                Request.Builder()
                    .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", protocolVersion),
                overrideUrl = target,
            ).build()
            val outgoing = if (singleDispatch) baseRequest.withSingleHttpDispatch() else baseRequest
            val call = httpClient.newCall(outgoing)
            activePostCall = call
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        pendingResponses.remove(idKey)
                        val errorJson = runCatching {
                            response.readBoundedUtf8(MAX_ERROR_BODY_BYTES).takeIf(String::isNotBlank)?.let(::JSONObject)
                        }.getOrNull()
                        throw McpHttpStatusException(
                            code = response.code,
                            safeMessage = if (protectedEndpoint) "" else response.message.take(200).ifBlank { "HTTP ${response.code}" },
                            jsonRpcCode = errorJson?.optJSONObject("error")?.optInt("code"),
                        )
                    }
                    // Some hybrid SSE servers return the JSON-RPC response synchronously in the POST 200 body.
                    if (response.code == 200) {
                        val contentType = response.header("Content-Type").orEmpty()
                        if (contentType.contains("application/json", ignoreCase = true)) {
                            val raw = response.readBoundedUtf8(maxResponseBytes).trim()
                            if (raw.startsWith("{")) {
                                val direct = runCatching { JSONObject(raw) }.getOrNull()
                                if (direct != null && (direct.opt("id")?.toString() == idKey || direct.has("error"))) {
                                    pendingResponses.remove(idKey)
                                    return unwrapErrorOrReturn(direct)
                                }
                            }
                        }
                    }
                }
            } finally {
                if (activePostCall === call) activePostCall = null
            }
            val json = try {
                future.get(requestTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                throw SocketTimeoutException("MCP SSE 响应超时")
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("MCP SSE 请求已中断")
            } catch (execution: ExecutionException) {
                val cause = execution.cause
                when (cause) {
                    is IOException -> throw cause
                    is RuntimeException -> throw cause
                    else -> throw IOException("MCP SSE 请求失败", cause)
                }
            }
            return unwrapErrorOrReturn(json)
        } finally {
            pendingResponses.remove(idKey)
        }
    }

    fun notification(body: JSONObject, protocolVersion: String) {
        check(!closed.get()) { "MCP SSE 客户端已关闭" }
        val target = messageEndpoint ?: connect()
        val outgoing = authorization.applyTo(
            Request.Builder()
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", protocolVersion),
            overrideUrl = target,
        ).build()
        val call = httpClient.newCall(outgoing)
        activePostCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw McpHttpStatusException(
                        code = response.code,
                        safeMessage = if (protectedEndpoint) "" else response.message.take(200).ifBlank { "HTTP ${response.code}" },
                    )
                }
            }
        } finally {
            if (activePostCall === call) activePostCall = null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sseCall?.cancel()
        activePostCall?.cancel()
        val error = IOException("MCP SSE 客户端已关闭")
        endpointFuture.completeExceptionally(error)
        failAllPending(error)
        readerThread?.interrupt()
    }

    private fun startReader() {
        val thread = Thread({ readSseLoop() }, "nexo-mcp-sse-reader").apply { isDaemon = true }
        readerThread = thread
        thread.start()
    }

    private fun readSseLoop() {
        var currentUrl = authorization.endpointUrl
        try {
            var response: Response? = null
            for (hop in 0..MAX_REDIRECTS) {
                val request = authorization.applyTo(
                    Request.Builder()
                        .get()
                        .header("Accept", "text/event-stream")
                        .header("Cache-Control", "no-cache"),
                    overrideUrl = currentUrl,
                ).build()
                val call = streamClient.newCall(request)
                sseCall = call
                if (closed.get()) {
                    call.cancel()
                    return
                }
                val candidate = call.execute()
                if (candidate.code in REDIRECT_STATUS_CODES && hop < MAX_REDIRECTS) {
                    val location = candidate.header("Location")
                    candidate.close()
                    if (location.isNullOrBlank()) {
                        failTransport(McpHttpStatusException(candidate.code, if (protectedEndpoint) "" else "HTTP ${candidate.code}"))
                        return
                    }
                    currentUrl = resolveSameOriginEndpoint(currentUrl, location)
                    continue
                }
                response = candidate
                break
            }
            val activeResponse = response ?: throw IOException("MCP SSE 重定向次数超限")
            activeResponse.use { resp ->
                if (!resp.isSuccessful) {
                    failTransport(
                        McpHttpStatusException(
                            code = resp.code,
                            safeMessage = if (protectedEndpoint) "" else resp.message.take(200).ifBlank { "HTTP ${resp.code}" },
                        ),
                    )
                    return
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (!contentType.contains("text/event-stream", ignoreCase = true)) {
                    failTransport(IOException("MCP SSE 端点未返回 text/event-stream"))
                    return
                }
                consumeStream(resp.body.source(), currentUrl)
            }
            failTransport(IOException("MCP SSE 流已结束"))
        } catch (failure: Exception) {
            failTransport(failure)
        }
    }

    private fun consumeStream(source: BufferedSource, sseUrl: HttpUrl) {
        var eventName: String? = null
        val dataLines = mutableListOf<String>()
        var eventBytes = 0L
        var reverseCount = 0

        fun dispatchEvent() {
            val currentName = eventName
            eventName = null
            eventBytes = 0L
            if (dataLines.isEmpty()) return
            val payload = dataLines.joinToString("\n")
            dataLines.clear()
            val trimmed = payload.trim()
            if (trimmed.isEmpty()) return

            if (!endpointFuture.isDone &&
                (currentName.equals("endpoint", ignoreCase = true) ||
                    (currentName == null && !trimmed.startsWith("{")))
            ) {
                try {
                    val resolved = resolveSameOriginEndpoint(sseUrl, trimmed)
                    messageEndpoint = resolved
                    endpointFuture.complete(resolved)
                } catch (invalid: Exception) {
                    endpointFuture.completeExceptionally(invalid)
                }
                return
            }

            if (currentName != null && !currentName.equals("message", ignoreCase = true)) return
            val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return
            if (json.has("method") && json.has("id") && !json.isNull("id")) {
                if (++reverseCount <= MAX_REVERSE_REQUESTS) {
                    val reply = if (json.optString("method") == "ping") {
                        JSONObject().put("jsonrpc", "2.0").put("id", json.get("id")).put("result", JSONObject())
                    } else {
                        McpInputRoundTrips.reverseReply(json, elicitation, SSE_PROTOCOL_VERSION)
                    }
                    sendReverseReplyAsync(reply)
                }
                return
            }
            val id = json.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString() ?: return
            pendingResponses.remove(id)?.complete(json)
        }

        while (!closed.get()) {
            val line = source.readBoundedLine(MAX_EVENT_BYTES - eventBytes) ?: break
            eventBytes += line.toByteArray().size + 1L
            if (eventBytes > MAX_EVENT_BYTES) throw IOException("MCP SSE 事件超过大小限制")
            when {
                line.isEmpty() -> dispatchEvent()
                line.startsWith(":") -> Unit
                line.startsWith("event:") -> eventName = line.removePrefix("event:").trim()
                line.startsWith("data:") -> dataLines += line.removePrefix("data:").removePrefix(" ")
            }
        }
        dispatchEvent()
    }

    private fun sendReverseReplyAsync(reply: JSONObject) {
        val target = messageEndpoint ?: return
        val outgoing = authorization.applyTo(
            Request.Builder()
                .post(reply.toString().toRequestBody(JSON_MEDIA_TYPE))
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", SSE_PROTOCOL_VERSION),
            overrideUrl = target,
        ).build()
        httpClient.newCall(outgoing).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    private fun unwrapErrorOrReturn(json: JSONObject): JSONObject {
        json.optJSONObject("error")?.let { error ->
            throw McpJsonRpcException(
                code = error.optInt("code"),
                safeMessage = if (protectedEndpoint) "" else error.optString("message").take(200),
            )
        }
        return json
    }

    private fun failTransport(failure: Throwable) {
        endpointFuture.completeExceptionally(failure)
        failAllPending(failure)
    }

    private fun failAllPending(failure: Throwable) {
        val iterator = pendingResponses.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            entry.value.completeExceptionally(failure)
        }
    }

    private fun Response.readBoundedUtf8(maxBytes: Long): String {
        val bytes = body.source().use { source ->
            val buffer = Buffer()
            while (buffer.size <= maxBytes) {
                val read = source.read(buffer, minOf(8_192L, maxBytes + 1L - buffer.size))
                if (read == -1L) break
            }
            buffer.readByteArray()
        }
        require(bytes.size <= maxBytes) { "MCP 响应超过大小限制" }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun BufferedSource.readBoundedLine(remainingBytes: Long): String? {
        if (remainingBytes <= 0L) throw IOException("MCP SSE 事件超过大小限制")
        val newline = indexOf('\n'.code.toByte(), 0L, remainingBytes + 1L)
        if (newline >= 0L) {
            val line = readUtf8(newline)
            skip(1L)
            return line.removeSuffix("\r")
        }
        if (request(remainingBytes + 1L)) throw IOException("MCP SSE 事件超过大小限制")
        if (exhausted()) return null
        val tail = readUtf8().removeSuffix("\r")
        return tail.ifEmpty { null }
    }

    companion object {
        const val SSE_PROTOCOL_VERSION = "2024-11-05"
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000L
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 60_000L
        private const val DEFAULT_MAX_RESPONSE_BYTES = 1_048_576L
        private const val MAX_ERROR_BODY_BYTES = 64L * 1024
        private const val MAX_EVENT_BYTES = 12L * 1024 * 1024
        private const val MAX_REDIRECTS = 3
        private const val MAX_REVERSE_REQUESTS = 8
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 307, 308)
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun isExplicitSseEndpoint(url: HttpUrl): Boolean =
            url.encodedPath.trimEnd('/').lowercase(Locale.ROOT).endsWith("/sse")

        fun isMessageEndpoint(url: HttpUrl): Boolean =
            url.encodedPath.trimEnd('/').lowercase(Locale.ROOT).endsWith("/message")

        fun resolveSameOriginEndpoint(base: HttpUrl, rawEndpoint: String): HttpUrl {
            val trimmed = rawEndpoint.trim()
            require(trimmed.isNotEmpty() && trimmed.length <= 4096 && trimmed.none(Char::isISOControl)) {
                "MCP SSE endpoint 无效"
            }
            val resolved = base.resolve(trimmed) ?: throw IOException("MCP SSE endpoint 无法解析")
            require(
                resolved.scheme == base.scheme &&
                    resolved.host.equals(base.host, ignoreCase = true) &&
                    resolved.port == base.port &&
                    resolved.username.isEmpty() &&
                    resolved.password.isEmpty(),
            ) { "MCP SSE endpoint 跨源被拒绝" }
            return resolved
        }
    }
}
