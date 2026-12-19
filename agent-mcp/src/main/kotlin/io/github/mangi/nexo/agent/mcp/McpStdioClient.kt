package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpProtocolMode
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Newline-delimited MCP stdio transport. The process is started on demand and reaped on close. */
class McpStdioClient(
    private val server: McpServerSetting,
    private val elicitation: ((JSONObject) -> JSONObject)? = null,
    private val recovery: McpRequestRecovery? = null,
    private val launchProcess: (android.content.Context?, McpServerSetting, String, Boolean) -> McpExecutionProcess = McpExecutionProcess::start,
    private val environment: McpCredential.StdioEnvironment? = null,
    private val appContext: () -> android.content.Context = { error("MCP Linux 执行环境未初始化") },
) : McpClient {
    private val requestIds = AtomicLong(1)
    private data class QueuedMessage(val json: JSONObject, val bytes: Long)
    private class PendingCall {
        val wake = Channel<Unit>(Channel.CONFLATED)
        @Volatile var response: QueuedMessage? = null
        @Volatile var failure: Throwable? = null
        val isDone: Boolean get() = response != null || failure != null
        fun complete(message: QueuedMessage) {
            response = message
            wake.trySend(Unit)
        }
        fun fail(error: Throwable) {
            if (response == null && failure == null) {
                failure = error
            }
            wake.trySend(Unit)
        }
        fun notifyReverse() {
            wake.trySend(Unit)
        }
    }
    private val routingLock = ReentrantLock()
    private val routingCondition = routingLock.newCondition()
    private val pendingCalls = HashMap<String, PendingCall>()
    private val unmatchedResponses = LinkedHashMap<String, QueuedMessage>()
    private val cancelledIds = LinkedHashSet<String>()
    private val reverseRequests = ArrayDeque<QueuedMessage>()
    private val queuedBytes = AtomicLong(0)
    @Volatile private var readerFailure: IOException? = null
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val initLock = Any()
    private val initMutex = Mutex()
    private val writeLock = Any()
    private val stderr = StringBuilder()
    @Volatile private var process: Process? = null
    @Volatile private var ownedProcess: McpExecutionProcess? = null
    @Volatile override var protocolVersion: String? = null
        private set

    fun isReusable(): Boolean =
        !closed.get() && readerFailure == null && (!started.get() || process?.isAlive == true)

    override fun discoverTools(): McpHttpClient.Discovery {
        ensureInitialized()
        val tools = mutableListOf<McpToolDefinition>()
        var cursor: String? = null
        var cacheTtlMs: Long? = null
        var pages = 0
        do {
            val params = JSONObject()
            cursor?.let { params.put("cursor", it) }
            val result = request("tools/list", params)
            if (protocolVersion == McpProtocolMode.LATEST && !result.has("resultType")) {
                check(server.protocolMode == McpProtocolMode.AUTO) { "MCP_LATEST_RESULT_TYPE_REQUIRED" }
                initializeLegacy()
                return discoverTools()
            }
            if (protocolVersion == McpProtocolMode.LATEST) require(result.optString("resultType") == "complete")
            val array = result.optJSONArray("tools") ?: JSONArray()
            for (index in 0 until array.length()) {
                parseTool(array.optJSONObject(index))?.let(tools::add)
            }
            cacheTtlMs = result.optJSONObject("cacheHints")?.optLong("ttlMs")?.takeIf { it > 0 }
            cursor = result.optString("nextCursor").takeIf(String::isNotBlank)
            pages += 1
        } while (cursor != null && pages < MAX_PAGES)
        return McpHttpClient.Discovery(
            protocolVersion = protocolVersion ?: McpProtocolMode.LATEST,
            tools = tools.take(MAX_TOOLS),
            cacheTtlMs = cacheTtlMs,
        )
    }

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        ensureInitialized()
        val params = JSONObject().put("name", tool.name).put("arguments", arguments)
        val initial = request("tools/call", params)
        return if (protocolVersion == McpProtocolMode.LATEST) McpInputRoundTrips.complete(initial, params, elicitation, recovery, "tools/call") { retry -> request("tools/call", retry) } else initial
    }

    suspend fun callToolSuspend(
        tool: McpToolDefinition,
        arguments: JSONObject,
        elicitationOverride: ((JSONObject) -> JSONObject)? = elicitation,
        recoveryOverride: McpRequestRecovery? = recovery,
    ): JSONObject {
        ensureInitializedSuspend(elicitationOverride)
        val params = JSONObject().put("name", tool.name).put("arguments", arguments)
        val initial = requestSuspend("tools/call", params, elicitationOverride)
        if (protocolVersion != McpProtocolMode.LATEST || initial.optString("resultType") != "input_required") {
            return initial
        }
        return withContext(Dispatchers.IO) {
            McpInputRoundTrips.complete(initial, params, elicitationOverride, recoveryOverride, "tools/call") { retry ->
                request("tools/call", retry, elicitationOverride)
            }
        }
    }

    override fun resumeRequest(method: String, params: JSONObject): JSONObject {
        require(server.protocolMode != McpProtocolMode.LEGACY && method in setOf("tools/call", "resources/read", "prompts/get"))
        require(params.optString("requestState").isNotEmpty()) { "MCP_OPAQUE_STATE_REQUIRED" }
        startProcess()
        protocolVersion = McpProtocolMode.LATEST
        return request(method, params)
    }

    override fun discoverCatalog(): McpHttpClient.Catalog {
        ensureInitialized()
        val resources = runCatching { listResources() }.getOrNull()
        val prompts = runCatching { listPrompts() }.getOrNull()
        return McpHttpClient.Catalog(
            resources = resources?.first.orEmpty(),
            prompts = prompts?.first.orEmpty(),
            resourcesSupported = resources != null,
            promptsSupported = prompts != null,
            resourcesTruncated = resources?.second ?: false,
            promptsTruncated = prompts?.second ?: false,
        )
    }

    override fun readResource(uri: String): String = readResourcePreview(uri).text

    override fun readResourcePreview(uri: String): McpHttpClient.ContentPreview {
        return McpContentPreview.fromResources(readResourceContents(uri), MAX_CONTENT_BYTES)
    }

    override fun readResourceContents(uri: String): JSONArray {
        require(uri.isNotBlank() && uri.length <= 4096 && uri.none(Char::isISOControl)) { "MCP 资源地址无效" }
        ensureInitialized()
        val params = JSONObject().put("uri", uri)
        val initial = request("resources/read", params)
        val result = if (protocolVersion == McpProtocolMode.LATEST) McpInputRoundTrips.complete(initial, params, elicitation, recovery, "resources/read") { retry -> request("resources/read", retry) } else initial
        return result.optJSONArray("contents") ?: error("MCP 资源响应缺少 contents")
    }

    suspend fun readResourceContentsSuspend(
        uri: String,
        elicitationOverride: ((JSONObject) -> JSONObject)? = elicitation,
        recoveryOverride: McpRequestRecovery? = recovery,
    ): JSONArray {
        require(uri.isNotBlank() && uri.length <= 4096 && uri.none(Char::isISOControl)) { "MCP 资源地址无效" }
        ensureInitializedSuspend(elicitationOverride)
        val params = JSONObject().put("uri", uri)
        val initial = requestSuspend("resources/read", params, elicitationOverride)
        val result = if (protocolVersion == McpProtocolMode.LATEST && initial.optString("resultType") == "input_required") {
            withContext(Dispatchers.IO) {
                McpInputRoundTrips.complete(initial, params, elicitationOverride, recoveryOverride, "resources/read") { retry ->
                    request("resources/read", retry, elicitationOverride)
                }
            }
        } else {
            initial
        }
        return result.optJSONArray("contents") ?: error("MCP 资源响应缺少 contents")
    }

    override fun getPrompt(
        prompt: McpHttpClient.PromptSummary,
        arguments: Map<String, String>,
    ): McpHttpClient.ContentPreview {
        ensureInitialized()
        val params = JSONObject().put("name", prompt.name).put("arguments", JSONObject(arguments))
        val initial = request("prompts/get", params)
        val result = if (protocolVersion == McpProtocolMode.LATEST) McpInputRoundTrips.complete(initial, params, elicitation, recovery, "prompts/get") { retry -> request("prompts/get", retry) } else initial
        return McpContentPreview.fromPrompt(
            result.optJSONArray("messages") ?: error("MCP 提示模板响应缺少 messages"),
            MAX_CONTENT_BYTES,
        )
    }

    private fun ensureInitialized() {
        if (protocolVersion != null) return
        synchronized(initLock) {
            if (protocolVersion != null) return
            startProcess()
            if (server.protocolMode == McpProtocolMode.LEGACY || server.lastProtocolVersion in LEGACY_VERSIONS) {
                initializeLegacy(); return
            }
            protocolVersion = McpProtocolMode.LATEST
            if (server.protocolMode == McpProtocolMode.AUTO) {
                // Negotiate with a read before an effectful tool, never by replaying tools/call.
                val probe = try { request("tools/list", JSONObject()) }
                catch (failure: McpJsonRpcException) {
                    if (failure.code !in setOf(-32600, -32601, -32602, -32000, -32002)) {
                        protocolVersion = null
                        throw failure
                    }
                    initializeLegacy(); return
                } catch (failure: Throwable) {
                    protocolVersion = null
                    throw failure
                }
                if (!probe.has("resultType")) initializeLegacy()
                else require(probe.optString("resultType") == "complete") { "MCP_DISCOVERY_RESULT_INVALID" }
            }
        }
    }

    private suspend fun ensureInitializedSuspend(elicitationHandler: ((JSONObject) -> JSONObject)?) {
        if (protocolVersion != null) return
        initMutex.withLock {
            if (protocolVersion != null) return@withLock
            withContext(Dispatchers.IO) { startProcess() }
            if (server.protocolMode == McpProtocolMode.LEGACY || server.lastProtocolVersion in LEGACY_VERSIONS) {
                initializeLegacySuspend(elicitationHandler); return@withLock
            }
            protocolVersion = McpProtocolMode.LATEST
            if (server.protocolMode == McpProtocolMode.AUTO) {
                val probe = try { requestSuspend("tools/list", JSONObject(), elicitationHandler) }
                catch (failure: McpJsonRpcException) {
                    if (failure.code !in setOf(-32600, -32601, -32602, -32000, -32002)) {
                        protocolVersion = null
                        throw failure
                    }
                    initializeLegacySuspend(elicitationHandler); return@withLock
                } catch (failure: Throwable) {
                    protocolVersion = null
                    throw failure
                }
                if (!probe.has("resultType")) initializeLegacySuspend(elicitationHandler)
                else require(probe.optString("resultType") == "complete") { "MCP_DISCOVERY_RESULT_INVALID" }
            }
        }
    }

    private fun initializeLegacy() {
        startProcess()
        protocolVersion = null
        val params = JSONObject().put("protocolVersion", McpProtocolMode.LEGACY)
            .put("capabilities", McpInputRoundTrips.capabilities(elicitation != null))
            .put("clientInfo", JSONObject().put("name", "Nexo").put("version", "1"))
        val result = request("initialize", params)
        val selected = result.optString("protocolVersion")
        require(selected in LEGACY_VERSIONS) { "MCP_PROTOCOL_VERSION_UNSUPPORTED" }
        protocolVersion = selected
        send(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"))
    }

    private suspend fun initializeLegacySuspend(elicitationHandler: ((JSONObject) -> JSONObject)?) {
        withContext(Dispatchers.IO) { startProcess() }
        protocolVersion = null
        val params = JSONObject().put("protocolVersion", McpProtocolMode.LEGACY)
            .put("capabilities", McpInputRoundTrips.capabilities(elicitationHandler != null))
            .put("clientInfo", JSONObject().put("name", "Nexo").put("version", "1"))
        val result = requestSuspend("initialize", params, elicitationHandler)
        val selected = result.optString("protocolVersion")
        require(selected in LEGACY_VERSIONS) { "MCP_PROTOCOL_VERSION_UNSUPPORTED" }
        protocolVersion = selected
        withContext(Dispatchers.IO) {
            send(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"))
        }
    }

    private fun buildRequestMessage(
        id: Long,
        method: String,
        params: JSONObject,
        elicitationEnabled: Boolean,
    ): JSONObject {
        val decorated = JSONObject(params.toString())
        if (protocolVersion == McpProtocolMode.LATEST) decorated.put("_meta", (decorated.optJSONObject("_meta") ?: JSONObject())
            .put("io.modelcontextprotocol/protocolVersion", McpProtocolMode.LATEST)
            .put("io.modelcontextprotocol/clientInfo", JSONObject().put("name", "Nexo").put("version", "1"))
            .put("io.modelcontextprotocol/clientCapabilities", McpInputRoundTrips.capabilities(elicitationEnabled)))
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", decorated)
    }

    private fun registerPending(id: Long): PendingCall {
        val idKey = id.toString()
        val pending = PendingCall()
        routingLock.withLock {
            val early = unmatchedResponses.remove(idKey)
            if (early != null) {
                queuedBytes.addAndGet(-early.bytes)
                pending.complete(early)
            } else {
                readerFailure?.let { failure ->
                    pending.fail(failure)
                } ?: run {
                    pendingCalls[idKey] = pending
                }
            }
        }
        return pending
    }

    private fun unregisterPending(id: Long, markCancelled: Boolean) {
        val idKey = id.toString()
        routingLock.withLock {
            pendingCalls.remove(idKey)
            if (markCancelled) {
                if (cancelledIds.size >= MAX_CANCELLED_IDS) {
                    val oldest = cancelledIds.iterator()
                    if (oldest.hasNext()) {
                        oldest.next()
                        oldest.remove()
                    }
                }
                cancelledIds.add(idKey)
            }
        }
    }

    private fun pollReverseRequest(): QueuedMessage? = routingLock.withLock {
        val next = reverseRequests.removeFirstOrNull() ?: return@withLock null
        queuedBytes.addAndGet(-next.bytes)
        next
    }

    private fun decodeResponse(response: JSONObject, method: String): JSONObject {
        response.optJSONObject("error")?.let { error ->
            throw McpJsonRpcException(
                error.optInt("code"),
                error.optString("message").take(200),
            )
        }
        return response.optJSONObject("result")
            ?: if (method == "tools/call") throw IOException("MCP stdio 工具响应缺少结果") else JSONObject()
    }

    private fun sendCancellationNotification(requestId: Long, reason: String = "cancelled") {
        val notification = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/cancelled")
            .put(
                "params",
                JSONObject()
                    .put("requestId", requestId)
                    .put("reason", reason),
            )
        runCatching { sendRaw(notification) }
    }

    private fun request(
        method: String,
        params: JSONObject,
        elicitationHandler: ((JSONObject) -> JSONObject)? = elicitation,
    ): JSONObject {
        val id = requestIds.getAndIncrement()
        val message = buildRequestMessage(id, method, params, elicitationHandler != null)
        val pending = registerPending(id)
        var writeStarted = false
        var completed = false
        try {
            send(message) { writeStarted = true }
            val result = awaitResponse(pending, method, elicitationHandler)
            completed = true
            return result
        } catch (failure: Exception) {
            if (failure is RunStopSignal ||
                failure is CancellationException) {
                if (writeStarted) sendCancellationNotification(id, "cancelled")
                throw failure
            }
            if (failure is McpJsonRpcException) throw failure
            RunExecutionScope.current()?.let { controller ->
                try {
                    controller.throwIfStopped()
                } catch (stopped: Exception) {
                    if (writeStarted) sendCancellationNotification(id, "cancelled")
                    throw stopped
                }
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                if (writeStarted) sendCancellationNotification(id, "cancelled")
            }
            if (method == "tools/call" && writeStarted) throw McpToolCallUnconfirmed(failure)
            throw failure
        } finally {
            if (!completed) unregisterPending(id, markCancelled = writeStarted)
        }
    }

    private suspend fun requestSuspend(
        method: String,
        params: JSONObject,
        elicitationHandler: ((JSONObject) -> JSONObject)? = elicitation,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        val id = requestIds.getAndIncrement()
        val message = buildRequestMessage(id, method, params, elicitationHandler != null)
        val pending = registerPending(id)
        var writeStarted = false
        var completed = false
        try {
            withContext(Dispatchers.IO) {
                send(message) { writeStarted = true }
            }
            val result = awaitResponseSuspend(pending, method, elicitationHandler)
            completed = true
            return result
        } catch (cancelled: CancellationException) {
            if (writeStarted) sendCancellationNotification(id, "cancelled")
            throw cancelled
        } catch (failure: Exception) {
            if (failure is RunStopSignal) {
                if (writeStarted) sendCancellationNotification(id, "cancelled")
                throw failure
            }
            if (failure is McpJsonRpcException) throw failure
            RunExecutionScope.current()?.let { controller ->
                try {
                    controller.throwIfStopped()
                } catch (stopped: Exception) {
                    if (writeStarted) sendCancellationNotification(id, "cancelled")
                    throw stopped
                }
            }
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
                if (writeStarted) sendCancellationNotification(id, "cancelled")
            }
            if (method == "tools/call" && writeStarted) throw McpToolCallUnconfirmed(failure)
            throw failure
        } finally {
            if (!completed) unregisterPending(id, markCancelled = writeStarted)
        }
    }

    private fun awaitResponse(
        pending: PendingCall,
        method: String,
        elicitationHandler: ((JSONObject) -> JSONObject)?,
    ): JSONObject {
        var deadline = System.nanoTime() + REQUEST_TIMEOUT_MS * 1_000_000L
        var reverseCount = 0
        while (System.nanoTime() < deadline) {
            if (closed.get()) throw IOException("MCP stdio client is closed")
            if (Thread.currentThread().isInterrupted) throw InterruptedException("MCP stdio request interrupted")
            RunExecutionScope.current()?.throwIfStopped()
            pending.response?.let { return decodeResponse(it.json, method) }
            pending.failure?.let { throw it }
            val reverse = pollReverseRequest()
            if (reverse != null) {
                require(++reverseCount <= 8) { "MCP_REVERSE_REQUEST_LIMIT" }
                val started = System.nanoTime()
                send(McpInputRoundTrips.reverseReply(reverse.json, elicitationHandler, protocolVersion))
                deadline += System.nanoTime() - started // User think time is not a transport timeout.
                continue
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1L)
            routingLock.withLock {
                if (!pending.isDone && reverseRequests.isEmpty() && !closed.get()) {
                    routingCondition.await(minOf(100L, remainingMs), TimeUnit.MILLISECONDS)
                }
            }
        }
        throw IOException(
            "MCP stdio 请求超时：$method",
        )
    }

    private suspend fun awaitResponseSuspend(
        pending: PendingCall,
        method: String,
        elicitationHandler: ((JSONObject) -> JSONObject)?,
    ): JSONObject {
        var deadline = System.nanoTime() + REQUEST_TIMEOUT_MS * 1_000_000L
        var reverseCount = 0
        while (System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            if (closed.get()) throw IOException("MCP stdio client is closed")
            RunExecutionScope.current()?.throwIfStopped()
            pending.response?.let { return decodeResponse(it.json, method) }
            pending.failure?.let { throw it }
            val reverse = pollReverseRequest()
            if (reverse != null) {
                require(++reverseCount <= 8) { "MCP_REVERSE_REQUEST_LIMIT" }
                val started = System.nanoTime()
                val reply = withContext(Dispatchers.IO) {
                    McpInputRoundTrips.reverseReply(reverse.json, elicitationHandler, protocolVersion)
                }
                withContext(Dispatchers.IO) { send(reply) }
                deadline += System.nanoTime() - started // User think time is not a transport timeout.
                continue
            }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1L)
            withTimeoutOrNull(minOf(100L, remainingMs)) {
                pending.wake.receive()
            }
        }
        throw IOException(
            "MCP stdio 请求超时：$method",
        )
    }

    private fun send(message: JSONObject, beforeWrite: () -> Unit = {}) {
        synchronized(writeLock) {
            RunExecutionScope.current()?.throwIfStopped()
            writeLineLocked(message, beforeWrite)
        }
    }

    private fun sendRaw(message: JSONObject) {
        synchronized(writeLock) {
            writeLineLocked(message)
        }
    }

    private fun writeLineLocked(message: JSONObject, beforeWrite: () -> Unit = {}) {
        val current = process?.takeIf { !closed.get() && it.isAlive } ?: error("MCP stdio 进程未运行")
        val bytes = (message.toString() + "\n").toByteArray(Charsets.UTF_8)
        beforeWrite()
        current.outputStream.write(bytes)
        current.outputStream.flush()
    }

    private fun readBoundedWireLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        var bytes = 0L
        while (true) {
            val value = reader.read()
            if (value < 0) return line.takeIf { it.isNotEmpty() }?.toString()?.removeSuffix("\r")
            if (value == '\n'.code) return line.toString().removeSuffix("\r")
            bytes += when { value < 0x80 -> 1; value < 0x800 -> 2; else -> 3 }
            require(bytes <= 12L * 1024 * 1024) { "MCP 响应超过大小限制" }
            line.append(value.toChar())
        }
    }

    private fun startProcess() {
        if (closed.get()) throw IllegalStateException("MCP stdio client is closed")
        if (!started.compareAndSet(false, true)) return
        require(server.stdioCommand.isNotBlank()) { "请填写 MCP stdio 启动命令" }
        val commandLine = buildList {
            add(server.stdioCommand)
            addAll(server.stdioArguments)
        }.joinToString(" ", transform = ::shellQuote)
        val owned = try {
            val context = if (server.executionTarget == io.github.mangi.nexo.data.model.McpExecutionTarget.ANDROID) null
                else appContext()
            val values = environment?.values.orEmpty()
            launchProcess(context, server, mcpStdioLaunchScript(values.keys, commandLine), false).also { process ->
                try {
                    writeMcpStdioEnvironment(process.process.outputStream, values)
                } catch (failure: Throwable) {
                    process.close()
                    throw failure
                }
            }
        } catch (failure: Throwable) {
            started.set(false)
            // The process may include credential arguments; never echo its command or stderr.
            throw IOException(if (failure is IllegalArgumentException) failure.message ?: "MCP 执行位置无效" else "无法启动 MCP stdio 命令", failure)
        }
        ownedProcess = owned
        val running = owned.process
        process = running
        if (closed.get()) { owned.close(); ownedProcess = null; process = null; throw IOException("MCP stdio client is closed") }
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(running.inputStream, Charsets.UTF_8)).use { reader ->
                    while (!closed.get()) {
                        val line = readBoundedWireLine(reader) ?: break
                        if (line.isBlank()) continue
                        runCatching { JSONObject(line) }.getOrNull()?.let { json ->
                            val bytes = line.toByteArray(Charsets.UTF_8).size.toLong()
                            routeIncomingMessage(json, bytes)
                        }
                    }
                }
                if (!closed.get()) failAllPending(IOException("MCP stdio 响应流已结束"))
            }.onFailure { failure ->
                if (!closed.get()) failAllPending(
                    if (failure is IOException) failure else IOException("MCP stdio 响应流不可读取", failure),
                )
            }
        }, "nexo-mcp-stdio-reader").apply { isDaemon = true; start() }
        Thread({
            runCatching {
                BufferedReader(InputStreamReader(running.errorStream, Charsets.UTF_8)).use { reader ->
                    while (!closed.get()) {
                        val buffer = CharArray(1024)
                        val count = reader.read(buffer)
                        if (count < 0) break
                        synchronized(stderr) {
                            val keep = minOf(count, (MAX_STDERR_CHARS - stderr.length).coerceAtLeast(0))
                            if (keep > 0) stderr.append(buffer, 0, keep)
                        }
                    }
                }
            }
        }, "nexo-mcp-stdio-stderr").apply { isDaemon = true; start() }
    }

    private fun listResources(): Pair<List<McpHttpClient.ResourceSummary>, Boolean> {
        val values = mutableListOf<McpHttpClient.ResourceSummary>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val result = request("resources/list", JSONObject().apply { cursor?.let { put("cursor", it) } })
            val array = result.optJSONArray("resources") ?: JSONArray()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val uri = item.optString("uri")
                if (uri.isBlank()) continue
                values += McpHttpClient.ResourceSummary(
                    uri = uri,
                    name = item.optString("name").take(160).ifBlank { uri.take(160) },
                    description = item.optString("description").take(2_000),
                    mimeType = item.optString("mimeType").take(128),
                )
            }
            cursor = result.optString("nextCursor").takeIf(String::isNotBlank) ?: return values.take(MAX_RESOURCES) to false
        }
        return values.take(MAX_RESOURCES) to true
    }

    private fun listPrompts(): Pair<List<McpHttpClient.PromptSummary>, Boolean> {
        val values = mutableListOf<McpHttpClient.PromptSummary>()
        var cursor: String? = null
        repeat(MAX_PAGES) {
            val result = request("prompts/list", JSONObject().apply { cursor?.let { put("cursor", it) } })
            val array = result.optJSONArray("prompts") ?: JSONArray()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optString("name")
                if (name.isBlank()) continue
                val definitions = mutableListOf<McpHttpClient.PromptArgument>()
                item.optJSONArray("arguments")?.let { args ->
                    for (argIndex in 0 until args.length()) {
                        val argument = args.optJSONObject(argIndex) ?: continue
                        val argumentName = argument.optString("name")
                        if (argumentName.isBlank()) continue
                        definitions += McpHttpClient.PromptArgument(
                            name = argumentName,
                            description = argument.optString("description").take(2_000),
                            required = argument.optBoolean("required"),
                        )
                    }
                }
                values += McpHttpClient.PromptSummary(
                    name = name,
                    title = item.optString("title").take(160),
                    description = item.optString("description").take(2_000),
                    arguments = definitions.map { it.name },
                    argumentDefinitions = definitions.take(32),
                )
            }
            cursor = result.optString("nextCursor").takeIf(String::isNotBlank) ?: return values.take(MAX_PROMPTS) to false
        }
        return values.take(MAX_PROMPTS) to true
    }

    private fun parseTool(item: JSONObject?): McpToolDefinition? {
        item ?: return null
        val name = item.optString("name").takeIf { it.matches(TOOL_NAME) } ?: return null
        val schema = item.optJSONObject("inputSchema") ?: JSONObject().put("type", "object")
        val annotations = item.optJSONObject("annotations") ?: JSONObject()
        return McpToolDefinition(
            name = name,
            title = item.optString("title").take(160),
            description = item.optString("description").take(2_000),
            inputSchemaJson = schema.toString(),
            readOnlyHint = annotations.nullableBoolean("readOnlyHint"),
            destructiveHint = annotations.nullableBoolean("destructiveHint"),
            idempotentHint = annotations.nullableBoolean("idempotentHint"),
            openWorldHint = annotations.nullableBoolean("openWorldHint"),
        )
    }

    private fun routeIncomingMessage(json: JSONObject, bytes: Long) {
        if (json.has("method")) {
            if (!json.has("id") || json.isNull("id")) {
                // Server notification (e.g., notifications/progress, notifications/message): ignore without dropping responses.
                return
            }
            routingLock.withLock {
                if (queuedBytes.addAndGet(bytes) > MAX_QUEUED_BYTES || reverseRequests.size >= MAX_QUEUED_MESSAGES) {
                    queuedBytes.addAndGet(-bytes)
                    throw IOException("MCP stdio 待读响应超过预算")
                }
                reverseRequests.addLast(QueuedMessage(json, bytes))
                pendingCalls.values.forEach(PendingCall::notifyReverse)
                routingCondition.signalAll()
            }
            return
        }
        val idKey = json.opt("id")?.takeUnless { it == JSONObject.NULL }?.toString() ?: return
        routingLock.withLock {
            if (idKey in cancelledIds) return
            val waiter = pendingCalls.remove(idKey)
            if (waiter != null) {
                waiter.complete(QueuedMessage(json, 0L))
                routingCondition.signalAll()
                return
            }
            val replacedBytes = unmatchedResponses[idKey]?.bytes ?: 0L
            val delta = bytes - replacedBytes
            if (queuedBytes.addAndGet(delta) > MAX_QUEUED_BYTES ||
                (unmatchedResponses[idKey] == null && unmatchedResponses.size >= MAX_QUEUED_MESSAGES)
            ) {
                queuedBytes.addAndGet(-delta)
                throw IOException("MCP stdio 待读响应超过预算")
            }
            unmatchedResponses[idKey] = QueuedMessage(json, bytes)
            routingCondition.signalAll()
        }
    }

    private fun failAllPending(error: IOException) {
        routingLock.withLock {
            if (readerFailure == null) readerFailure = error
            pendingCalls.values.forEach { it.fail(error) }
            pendingCalls.clear()
            routingCondition.signalAll()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closedError = IOException("MCP stdio client is closed")
        routingLock.withLock {
            pendingCalls.values.forEach { it.fail(closedError) }
            pendingCalls.clear()
            unmatchedResponses.clear()
            reverseRequests.clear()
            cancelledIds.clear()
            queuedBytes.set(0)
            routingCondition.signalAll()
        }
        ownedProcess?.close()
        ownedProcess = null
        process = null
    }

    private fun stderrSnapshot(): String = synchronized(stderr) {
        stderr.toString().trim().take(400)
    }

    private fun JSONObject.nullableBoolean(key: String): Boolean? =
        if (has(key) && !isNull(key)) optBoolean(key) else null

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        val LEGACY_VERSIONS = setOf("2024-11-05", "2025-03-26", "2025-06-18", McpProtocolMode.LEGACY)
        const val REQUEST_TIMEOUT_MS = 120_000L
        const val MAX_PAGES = 8
        const val MAX_TOOLS = 128
        const val MAX_RESOURCES = 128
        const val MAX_PROMPTS = 128
        const val MAX_CONTENT_BYTES = 128 * 1024
        const val MAX_STDERR_CHARS = 4_000
        const val MAX_QUEUED_MESSAGES = 64
        const val MAX_QUEUED_BYTES = 16L * 1024 * 1024
        const val MAX_CANCELLED_IDS = 256
        val TOOL_NAME = Regex("[A-Za-z0-9_.-]{1,128}")
    }
}
