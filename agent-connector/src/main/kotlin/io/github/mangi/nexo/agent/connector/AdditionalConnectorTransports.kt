package io.github.mangi.nexo.agent.connector

import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import io.github.mangi.nexo.agent.capability.CapabilityHttpSession

private val ConnectorJsonMedia = "application/json; charset=utf-8".toMediaType()

private fun connectorHttpClient(): OkHttpClient = NexoHttpClient.forScope(TailscaleTrafficScope.CONNECTORS).newBuilder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false)
    .build()

private fun connectorJson(response: okhttp3.Response): JSONObject {
    require(response.body.contentLength() <= 1024L * 1024L) { "连接响应超过 1 MiB" }
    val source = response.body.source()
    require(!source.request(1024L * 1024L + 1)) { "连接响应超过 1 MiB" }
    return JSONObject(source.readUtf8())
}

class JsonRpcConnectorTransport(
    private val endpoint: String,
    private val bearerToken: String?,
    private val security: ConnectorSecurityManager,
    private val extraHeadersProvider: () -> Map<String, String> = { emptyMap() },
) : ConnectorTransport {
    private val client = connectorHttpClient()
    private val http = CapabilityHttpSession(client)

    override val descriptor = ConnectorDescriptor(
        id = "jsonrpc:$endpoint",
        name = "JSON-RPC 2.0",
        kind = ConnectorKind.JSON_RPC,
        transport = "http-json-rpc",
        capabilities = listOf(ConnectorCapability("call", "调用 JSON-RPC 方法", "发送标准 JSON-RPC 2.0 请求。", destructive = true)),
    )

    override suspend fun probe(): ConnectorHealth = withContext(Dispatchers.IO) {
        runCatching {
            security.validateEndpoint(endpoint)
            val response = execute("rpc.discover", JSONObject())
            ConnectorHealth(response.success || response.errorCode == "JSON_RPC_ERROR",
                if (response.success) "JSON-RPC 已响应" else if (response.errorCode == "JSON_RPC_ERROR") "JSON-RPC 端点可达" else "JSON-RPC 响应格式无效")
        }.getOrElse { it.connectorProbeFailure("JSON-RPC 连接失败") }
    }

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult {
        security.authorize(descriptor, request, request.arguments.optBoolean("confirmed"))
        val method = request.arguments.optString("method")
        require(method.isNotBlank()) { "JSON-RPC 方法名不能为空" }
        val params = request.arguments.optJSONObject("params") ?: JSONObject()
        return withContext(Dispatchers.IO) { execute(method, params) }
    }

    private fun execute(method: String, params: JSONObject): ConnectorResult {
        security.validateEndpoint(endpoint)
        val id = UUID.randomUUID().toString()
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val builder = Request.Builder().url(endpoint).post(body.toString().toRequestBody(ConnectorJsonMedia))
            .header("Accept", "application/json")
        extraHeadersProvider().forEach { (k, v) -> builder.header(k, v) }
        bearerToken?.takeIf(String::isNotBlank)?.let { builder.header("Authorization", "Bearer $it") }
        return http.execute(builder.build()) rpc@ { response ->
            require(response.isSuccessful) { "JSON-RPC HTTP ${response.code}" }
            val value = connectorJson(response)
            fun invalid() = ConnectorResult(value, success = false, errorCode = "INVALID_JSON_RPC_RESPONSE", errorMessage = "JSON-RPC 响应版本、请求编号或结果格式不匹配")
            if (value.opt("jsonrpc") != "2.0" || value.opt("id") != id || value.has("result") == value.has("error")) return@rpc invalid()
            if (value.has("error")) {
                val failure = value.optJSONObject("error") ?: return@rpc invalid()
                val code = failure.opt("code") as? Number ?: return@rpc invalid()
                if (!code.toDouble().isFinite() || code.toDouble() != code.toLong().toDouble() || failure.opt("message") !is String) return@rpc invalid()
                ConnectorResult(value, success = false, errorCode = "JSON_RPC_ERROR", errorMessage = failure.getString("message"))
            } else ConnectorResult(value)
        }
    }

    override fun close() = http.close()
}

class GraphQlConnectorTransport(
    private val endpoint: String,
    private val bearerToken: String?,
    private val security: ConnectorSecurityManager,
    private val extraHeadersProvider: () -> Map<String, String> = { emptyMap() },
) : ConnectorTransport {
    private val client = connectorHttpClient()
    private val http = CapabilityHttpSession(client)

    override val descriptor = ConnectorDescriptor(
        id = "graphql:$endpoint",
        name = "GraphQL",
        kind = ConnectorKind.GRAPHQL,
        transport = "http-graphql",
        capabilities = listOf(ConnectorCapability("query", "执行 GraphQL", "发送查询、变更或订阅请求。", destructive = true)),
    )

    override suspend fun probe(): ConnectorHealth = withContext(Dispatchers.IO) {
        runCatching {
            security.validateEndpoint(endpoint)
            val response = post("query Query { __typename }", JSONObject())
            ConnectorHealth(response.success || response.errorCode == "GRAPHQL_ERROR",
                if (response.errorCode == "INVALID_GRAPHQL_RESPONSE") "GraphQL 响应格式无效" else "GraphQL 端点已响应")
        }.getOrElse { it.connectorProbeFailure("GraphQL 连接失败") }
    }

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult {
        security.authorize(descriptor, request, request.arguments.optBoolean("confirmed"))
        val query = request.arguments.optString("query")
        require(query.isNotBlank()) { "GraphQL 查询不能为空" }
        val variables = request.arguments.optJSONObject("variables") ?: JSONObject()
        return withContext(Dispatchers.IO) { post(query, variables) }
    }

    private fun post(query: String, variables: JSONObject): ConnectorResult {
        security.validateEndpoint(endpoint)
        val payload = JSONObject().put("query", query).put("variables", variables)
        val builder = Request.Builder().url(endpoint).post(payload.toString().toRequestBody(ConnectorJsonMedia))
            .header("Accept", "application/json")
        extraHeadersProvider().forEach { (k, v) -> builder.header(k, v) }
        bearerToken?.takeIf(String::isNotBlank)?.let { builder.header("Authorization", "Bearer $it") }
        return http.execute(builder.build()) { response ->
            require(response.isSuccessful) { "GraphQL HTTP ${response.code}" }
            val value = connectorJson(response)
            if (value.has("errors")) {
                val errors = value.optJSONArray("errors")
                if (errors == null || errors.length() == 0) ConnectorResult(value, success = false,
                    errorCode = "INVALID_GRAPHQL_RESPONSE", errorMessage = "GraphQL 错误列表格式无效")
                else ConnectorResult(value, success = false, errorCode = "GRAPHQL_ERROR",
                    errorMessage = errors.optJSONObject(0)?.optString("message")?.takeIf(String::isNotBlank) ?: "GraphQL 执行失败")
            } else if (!value.has("data")) ConnectorResult(value, success = false,
                errorCode = "INVALID_GRAPHQL_RESPONSE", errorMessage = "GraphQL 响应缺少 data 或 errors")
            else ConnectorResult(value)
        }
    }

    override fun close() = http.close()
}

class SseConnectorTransport(
    private val endpoint: String,
    private val bearerToken: String?,
    private val security: ConnectorSecurityManager,
    private val extraHeadersProvider: () -> Map<String, String> = { emptyMap() },
) : ConnectorTransport {
    private val client = connectorHttpClient()
    private val http = CapabilityHttpSession(client)

    override val descriptor = ConnectorDescriptor(
        id = "sse:$endpoint",
        name = "SSE",
        kind = ConnectorKind.SSE,
        transport = "text/event-stream",
        capabilities = listOf(ConnectorCapability("listen", "读取 SSE 事件", "读取有限数量的服务端事件后关闭连接。")),
    )

    override suspend fun probe(): ConnectorHealth = withContext(Dispatchers.IO) {
        runCatching {
            security.validateEndpoint(endpoint)
            val request = request(maxEvents = 1)
            http.execute(request) { response ->
                require(response.isSuccessful) { "SSE HTTP ${response.code}" }
                require(response.header("Content-Type").orEmpty().startsWith("text/event-stream")) { "端点未返回 text/event-stream" }
            }
            ConnectorHealth(true, "SSE 端点可连接")
        }.getOrElse { it.connectorProbeFailure("SSE 连接失败") }
    }

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult {
        security.authorize(descriptor, request, request.arguments.optBoolean("confirmed"))
        val max = request.arguments.optInt("max_events", 20).coerceIn(1, 200)
        val events = withContext(Dispatchers.IO) { readEvents(request(max), max) }
        return ConnectorResult(json = JSONObject().put("events", events), events = events)
    }

    private fun request(maxEvents: Int): Request {
        val builder = Request.Builder().url(endpoint).get().header("Accept", "text/event-stream")
        extraHeadersProvider().forEach { (k, v) -> builder.header(k, v) }
        bearerToken?.takeIf(String::isNotBlank)?.let { builder.header("Authorization", "Bearer $it") }
        builder.header("X-Nexo-Max-Events", maxEvents.toString())
        return builder.build()
    }

    private fun readEvents(request: Request, maximum: Int): List<JSONObject> {
        val events = mutableListOf<JSONObject>()
        http.execute(request) { response ->
            require(response.isSuccessful) { "SSE HTTP ${response.code}" }
            val source = response.body.source()
            val data = StringBuilder()
            var totalBytes = 0L
            while (events.size < maximum && !source.exhausted()) {
                val line = try { source.readUtf8LineStrict(64L * 1024L) } catch (_: java.io.EOFException) {
                    require(source.buffer.size <= 64L * 1024L) { "SSE 单行过大" }; source.readUtf8()
                }
                totalBytes += line.toByteArray(Charsets.UTF_8).size + 1
                require(totalBytes <= 1024L * 1024L) { "SSE 响应超过 1 MiB" }
                if (line.isBlank()) {
                    if (data.isNotEmpty()) {
                        events += runCatching { JSONObject(data.toString()) }
                            .getOrElse { JSONObject().put("data", data.toString()) }
                        data.clear()
                    }
                } else if (line.startsWith("data:")) {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.removePrefix("data:").trimStart())
                }
            }
        }
        return events
    }

    override fun close() = http.close()
}

class UnixSocketConnectorTransport(
    private val socketPath: String,
    private val security: ConnectorSecurityManager,
) : ConnectorTransport {
    private val lifecycleLock = Any()
    private var activeSocket: LocalSocket? = null
    private var closed = false
    private fun <T> withSocket(block: (LocalSocket) -> T): T {
        val socket = synchronized(lifecycleLock) { check(!closed) { "连接已关闭" }; LocalSocket().also { activeSocket = it } }
        try { return socket.use(block) } finally { synchronized(lifecycleLock) { if (activeSocket === socket) activeSocket = null } }
    }
    override fun close() { synchronized(lifecycleLock) { closed = true; activeSocket }?.close() }
    override val descriptor = ConnectorDescriptor(
        id = "unix:$socketPath",
        name = "Unix Domain Socket",
        kind = ConnectorKind.UNIX_SOCKET,
        transport = "local-socket",
        capabilities = listOf(ConnectorCapability("send", "发送 JSON", "向 Unix Domain Socket 发送一行 JSON 并读取响应。", destructive = true)),
    )

    override suspend fun probe(): ConnectorHealth = runCatching {
        withContext(Dispatchers.IO) { withSocket { socket -> socket.connect(resolveSocketAddress(socketPath)) } }
        ConnectorHealth(true, "Unix Socket 可连接")
    }.getOrElse { ConnectorHealth(false, it.message ?: "Unix Socket 连接失败") }

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult {
        security.authorize(descriptor, request, request.arguments.optBoolean("confirmed"))
        val payload = request.arguments.opt("payload") ?: JSONObject()
        return withContext(Dispatchers.IO) {
            withSocket { socket ->
                socket.connect(resolveSocketAddress(socketPath))
                socket.soTimeout = 15_000
                val writer = socket.outputStream.bufferedWriter(Charsets.UTF_8)
                writer.write(payload.toString()); writer.newLine(); writer.flush()
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = socket.inputStream.read(buffer)
                    if (count < 0) break
                    require(bytes.size() + count <= 256 * 1024) { "Socket 响应超过 256 KiB" }
                    bytes.write(buffer, 0, count)
                }
                val text = bytes.toString(Charsets.UTF_8.name())
                ConnectorResult(
                    json = runCatching { JSONObject(text) }.getOrElse { JSONObject().put("response", text) },
                    text = text,
                )
            }
        }
    }

    companion object {
        fun resolveSocketAddress(path: String): LocalSocketAddress {
            val trimmed = path.trim()
            return if (trimmed.startsWith("/")) {
                LocalSocketAddress(trimmed, LocalSocketAddress.Namespace.FILESYSTEM)
            } else {
                LocalSocketAddress(trimmed, LocalSocketAddress.Namespace.ABSTRACT)
            }
        }
    }
}

class ShellConnectorTransport(
    context: Context,
    private val security: ConnectorSecurityManager,
) : ConnectorTransport {
    private val appContext = context.applicationContext
    private val lifecycleLock = Any()
    private var closed = false
    private var activeProcess: Process? = null

    override val descriptor = ConnectorDescriptor(
        id = "shell:local",
        name = "Shell / STDIO",
        kind = ConnectorKind.SHELL,
        transport = "sh",
        capabilities = listOf(ConnectorCapability("exec", "执行命令", "在工作区运行 shell 命令并返回有界输出。", destructive = true)),
    )

    override suspend fun probe(): ConnectorHealth = ConnectorHealth(true, "系统 shell 可用")

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult = withContext(Dispatchers.IO) {
        security.authorize(descriptor, request, request.arguments.optBoolean("confirmed"))
        val command = request.arguments.optString("command")
        require(command.isNotBlank()) { "命令不能为空" }
        val timeout = request.arguments.optLong("timeout_ms", 30_000L).coerceIn(1_000L, 120_000L)
        val process = ProcessBuilder("sh", "-c", command)
            .directory(File(appContext.filesDir, "workspace").apply { mkdirs() })
            .redirectErrorStream(true)
            .start()
        synchronized(lifecycleLock) {
            if (closed) { process.destroyForcibly(); error("连接已关闭") }
            activeProcess = process
        }
        val reader = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "nexo-connector-shell-reader").apply { isDaemon = true } }
        try {
            val bytes = reader.submit<ByteArray> {
                ByteArrayOutputStream().use { output ->
                    val stream = process.inputStream
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > 512 * 1024) throw IOException("命令输出超过 512 KiB")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
            }.get(timeout, TimeUnit.MILLISECONDS)
            val exited = process.waitFor(1, TimeUnit.SECONDS)
            val exit = if (exited) process.exitValue() else null
            val text = bytes.toString(Charsets.UTF_8)
            ConnectorResult(JSONObject().put("exit_code", exit ?: JSONObject.NULL).put("output", text), text)
        } catch (_: TimeoutException) {
            process.destroyForcibly()
            throw IOException("命令执行超时")
        } finally {
            reader.shutdownNow()
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
            synchronized(lifecycleLock) { if (activeProcess === process) activeProcess = null }
        }
    }

    override fun close() {
        val process = synchronized(lifecycleLock) { closed = true; activeProcess }
        process?.destroyForcibly()
    }
}

class BroadcastConnectorTransport(
    context: Context,
    private val security: ConnectorSecurityManager,
) : ConnectorTransport {
    private val appContext = context.applicationContext
    override val descriptor = ConnectorDescriptor(
        id = "broadcast:local",
        name = "Broadcast",
        kind = ConnectorKind.BROADCAST,
        transport = "android-broadcast",
        capabilities = listOf(ConnectorCapability("send", "发送广播", "按显式 action 和目标包发送广播。", destructive = true)),
    )

    override suspend fun probe(): ConnectorHealth = ConnectorHealth(true, "BroadcastManager 可用")

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult = withContext(Dispatchers.IO) {
        security.authorize(descriptor, request, request.arguments.optBoolean("confirmed"))
        val action = request.arguments.optString("action")
        require(action.isNotBlank()) { "广播 action 不能为空" }
        val intent = Intent(action)
        request.arguments.optString("package").takeIf(String::isNotBlank)?.let { intent.setPackage(it) }
        val extras = request.arguments.optJSONObject("extras") ?: JSONObject()
        extras.keys().forEach { key -> intent.putExtra(key, extras.opt(key)?.toString()) }
        appContext.sendBroadcast(intent)
        ConnectorResult(JSONObject().put("sent", action))
    }
}

class MediaStoreConnectorTransport(
    context: Context,
    private val security: ConnectorSecurityManager,
) : ConnectorTransport {
    private val appContext = context.applicationContext
    override val descriptor = ConnectorDescriptor(
        id = "media:local",
        name = "MediaStore",
        kind = ConnectorKind.MEDIASTORE,
        transport = "content-provider",
        capabilities = listOf(ConnectorCapability("query", "查询媒体", "查询图片、视频或音频的 MediaStore 元数据。")),
    )

    override suspend fun probe(): ConnectorHealth = ConnectorHealth(true, "MediaStore 可用")

    override suspend fun invoke(request: ConnectorInvocation): ConnectorResult = withContext(Dispatchers.IO) {
        security.authorize(descriptor, request, false)
        val type = request.arguments.optString("type", "images")
        val collection = when (type) {
            "videos" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val limit = request.arguments.optInt("limit", 100).coerceIn(1, 500)
        val rows = mutableListOf<JSONObject>()
        appContext.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.SIZE),
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC",
        )?.use { cursor ->
            while (cursor.moveToNext() && rows.size < limit) {
                rows += JSONObject()
                    .put("id", cursor.getLong(0))
                    .put("name", cursor.getString(1))
                    .put("mimeType", cursor.getString(2))
                    .put("size", cursor.getLong(3))
            }
        }
        ConnectorResult(JSONObject().put("items", rows))
    }
}
