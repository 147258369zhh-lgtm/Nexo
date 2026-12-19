package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.terminal.shellQuote
import io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Ephemeral loopback JSON-RPC 2.0 reverse bridge allowing Ubuntu Python/Node plugin subprocesses
 * to invoke approved host capabilities (`storage.*`, `db.*`, `fs.*`, `secrets.*`, `models.*`,
 * `tools.*`, `network.fetch`, `bus.call`) with per-invocation 256-bit token authentication,
 * and acting as a strict domain-whitelisted loopback HTTP proxy for third-party plugins.
 */
class Plugin2ReverseHostBridge(
    private val isolatedExport: Boolean,
    private val hostBridge: suspend (method: String, params: JSONObject) -> JSONObject,
    private val networkUrlValidator: ((String) -> Unit)? = null,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val escalatedFailure = AtomicReference<Throwable?>(null)
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val token: String = generateToken()
    val url: String
        get() = "http://127.0.0.1:${socket.localPort}/rpc"
    val proxyUrl: String
        get() = "http://127.0.0.1:${socket.localPort}"

    fun clearEscalatedFailure() {
        escalatedFailure.set(null)
    }

    fun consumeEscalatedFailure(): Throwable? = escalatedFailure.getAndSet(null)

    init {
        bridgeScope.launch { acceptLoop() }
    }

    private fun acceptLoop() {
        while (!closed.get() && !socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            bridgeScope.launch {
                try {
                    handleClient(client)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    runCatching { client.close() }
                }
            }
        }
    }

    private suspend fun handleClient(client: Socket) {
        client.use { conn ->
            conn.soTimeout = 10_000
            val input = BufferedInputStream(conn.getInputStream())
            val output = BufferedOutputStream(conn.getOutputStream())
            val req = readHttpRequest(input) ?: run {
                writeHttpJson(output, 400, JSONObject().put("ok", false).put("error", "BAD_REQUEST"))
                return
            }
            if (req.method == "CONNECT" ||
                req.rawTarget.startsWith("http://", ignoreCase = true) ||
                req.rawTarget.startsWith("https://", ignoreCase = true)
            ) {
                handleProxyRequest(output, req)
                return
            }
            if (req.method != "POST" || req.path != "/rpc") {
                writeHttpJson(output, 404, JSONObject().put("ok", false).put("error", "NOT_FOUND"))
                return
            }
            val providedToken = req.headers["x-nexo-plugin-token"]
                ?.takeIf(String::isNotBlank)
                ?: req.headers["authorization"]
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substring(7)
                    ?.trim()
                    .orEmpty()
            if (!constantTimeEquals(token, providedToken)) {
                writeHttpJson(output, 401, JSONObject().put("ok", false).put("error", "UNAUTHORIZED"))
                return
            }
            if (isolatedExport) {
                writeHttpJson(
                    output,
                    403,
                    JSONObject().put("ok", false).put("code", "PLUGIN2_TOOL_HOST_ACCESS_DENIED")
                        .put("error", "跨插件工具不可访问宿主桥"),
                )
                return
            }
            val bodyJson = runCatching { JSONObject(req.body) }.getOrNull() ?: run {
                writeHttpJson(output, 400, JSONObject().put("ok", false).put("error", "INVALID_JSON"))
                return
            }
            val rpcId = bodyJson.opt("id")
            val rpcMethod = bodyJson.optString("method").trim()
            val rpcParams = bodyJson.optJSONObject("params") ?: JSONObject()
            if (rpcMethod.isEmpty()) {
                writeHttpJson(output, 400, JSONObject().put("ok", false).put("error", "METHOD_REQUIRED"))
                return
            }
            val reply = try {
                hostBridge(rpcMethod, rpcParams)
            } catch (suspended: RunSuspendedForApprovalException) {
                escalatedFailure.compareAndSet(null, suspended)
                JSONObject()
                    .put("ok", false)
                    .put("code", "WAITING_FOR_APPROVAL")
                    .put("error", suspended.message ?: "WAITING_FOR_APPROVAL")
            } catch (cancelled: AgentRunCancelledException) {
                escalatedFailure.compareAndSet(null, cancelled)
                JSONObject()
                    .put("ok", false)
                    .put("code", "PLUGIN2_CANCELLED")
                    .put("error", cancelled.message ?: "PLUGIN2_CANCELLED")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                JSONObject()
                    .put("ok", false)
                    .put("code", (failure as? Plugin2InvocationDenied)?.code ?: "PLUGIN2_HOST_ERROR")
                    .put("error", failure.message ?: failure.javaClass.simpleName)
            }
            val envelope = JSONObject().put("jsonrpc", "2.0")
            if (rpcId != null && rpcId != JSONObject.NULL) envelope.put("id", rpcId)
            if (reply.optBoolean("ok", false)) {
                envelope.put("ok", true).put("result", reply.opt("result") ?: JSONObject.NULL)
            } else {
                envelope.put("ok", false).put(
                    "error",
                    JSONObject()
                        .put("code", reply.optString("code", "HOST_ERROR"))
                        .put("message", reply.optString("error", "HOST_ERROR")),
                )
            }
            writeHttpJson(output, 200, envelope)
        }
    }

    private suspend fun handleProxyRequest(output: BufferedOutputStream, req: ParsedHttpRequest) {
        if (isolatedExport) {
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false).put("code", "PLUGIN2_TOOL_HOST_ACCESS_DENIED")
                    .put("error", "跨插件工具禁止发起外网请求"),
            )
            return
        }
        val targetUrl = if (req.method == "CONNECT") {
            val host = req.rawTarget.substringBefore(':').trim()
            "https://$host/"
        } else {
            req.rawTarget
        }
        try {
            networkUrlValidator?.invoke(targetUrl)
        } catch (denied: Plugin2InvocationDenied) {
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false).put("code", denied.code).put("error", denied.message.orEmpty()),
            )
            return
        } catch (err: Throwable) {
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false).put("code", "PLUGIN2_NETWORK_DENIED")
                    .put("error", err.message ?: "NETWORK_DENIED"),
            )
            return
        }
        if (req.method == "CONNECT") {
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false).put("code", "PLUGIN2_USE_HOST_BRIDGE_FETCH")
                    .put("error", "第三方插件禁止直连 TLS 隧道，请通过宿主桥 network.fetch 发起受控 HTTPS 请求"),
            )
            return
        }
        val headersJson = JSONObject()
        req.headers.forEach { (k, v) ->
            if (k !in setOf("proxy-connection", "host", "content-length", "x-nexo-plugin-token")) {
                headersJson.put(k, v)
            }
        }
        val params = JSONObject()
            .put("url", targetUrl)
            .put("method", req.method)
            .put("headers", headersJson)
            .apply { if (req.body.isNotEmpty()) put("body", req.body) }
        val reply = try {
            hostBridge("network.fetch", params)
        } catch (suspended: RunSuspendedForApprovalException) {
            escalatedFailure.compareAndSet(null, suspended)
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false)
                    .put("code", "WAITING_FOR_APPROVAL")
                    .put("error", suspended.message ?: "WAITING_FOR_APPROVAL"),
            )
            return
        } catch (cancelled: AgentRunCancelledException) {
            escalatedFailure.compareAndSet(null, cancelled)
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false)
                    .put("code", "PLUGIN2_CANCELLED")
                    .put("error", cancelled.message ?: "PLUGIN2_CANCELLED"),
            )
            return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false)
                    .put("code", (failure as? Plugin2InvocationDenied)?.code ?: "PLUGIN2_NETWORK_DENIED")
                    .put("error", failure.message ?: failure.javaClass.simpleName),
            )
            return
        }
        if (!reply.optBoolean("ok", false)) {
            writeHttpJson(
                output,
                403,
                JSONObject().put("ok", false)
                    .put("code", reply.optString("code", "PLUGIN2_NETWORK_DENIED"))
                    .put("error", reply.optString("error", "NETWORK_DENIED")),
            )
            return
        }
        val resultObj = reply.optJSONObject("result") ?: JSONObject()
        val upstreamStatus = resultObj.optInt("status", 200).coerceIn(200, 599)
        val upstreamBody = resultObj.optString("body", "")
        val bodyBytes = upstreamBody.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $upstreamStatus OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        runCatching { bridgeScope.cancel() }
    }

    private data class ParsedHttpRequest(
        val method: String,
        val rawTarget: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val headerBuf = java.io.ByteArrayOutputStream()
        var matched = 0
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            headerBuf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
            if (matched == 4) break
        }
        val lines = headerBuf.toString(Charsets.UTF_8.name()).split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val headers = linkedMapOf<String, String>()
        lines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val bodyBytes = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(bodyBytes, offset, contentLength - offset)
            if (read <= 0) break
            offset += read
        }
        return ParsedHttpRequest(
            method = requestLine[0].uppercase(),
            rawTarget = requestLine[1],
            path = requestLine[1].substringBefore('?'),
            headers = headers,
            body = String(bodyBytes, 0, offset, Charsets.UTF_8),
        )
    }

    private fun writeHttpJson(output: BufferedOutputStream, status: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    companion object {
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 1024 * 1024
        private val random = SecureRandom()

        fun generateToken(): String {
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        fun constantTimeEquals(expected: String, actual: String): Boolean {
            if (expected.isEmpty() || actual.isEmpty()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                actual.toByteArray(Charsets.UTF_8),
            )
        }
    }
}

/**
 * Ubuntu 24.04 LTS dual-engine subprocess backend for Plugin 2.0 `python` and `javascript` (`node`)
 * plugins. Speaks the exact same JSON-RPC 2.0 `plugin.invoke` protocol as QuickJS, enforces
 * read-only code mount isolation, private data directory scoping, hard timeout + process-group kill,
 * and mandatory `requireRootless = true` for [PluginTrustTier.THIRD_PARTY_IMPORTED].
 */
class UbuntuPluginSubprocessBackend(
    private val cacheRootProvider: () -> File,
    private val dataDirProvider: (pluginId: String) -> File,
    private val preferencesProvider: (record: Plugin2Record, isolatedExport: Boolean) -> JSONObject,
    private val runnerProvider: () -> UbuntuSubprocessRunner,
    private val appendLog: (pluginId: String, level: String, message: String) -> Unit = { _, _, _ -> },
    private val verifyCurrent: (Plugin2Record) -> Unit = {},
    private val defaultRootlessForTrusted: Boolean = true,
    private val networkUrlValidator: (Plugin2Record, String) -> Unit = ::defaultThirdPartyNetworkValidator,
    private val residentPool: Plugin2ResidentDaemonPool? = null,
) : Plugin2BackendEngine {

    private val rpcSeq = AtomicInteger(1)

    override val engineName: String = "ubuntu_subprocess"

    override fun supports(runtimeType: String): Boolean =
        runtimeType == Plugin2RuntimeTypes.PYTHON || runtimeType == Plugin2RuntimeTypes.JAVASCRIPT

    override fun isAvailable(record: Plugin2Record): Boolean {
        val runtime = record.manifest.runtime ?: return false
        if (!supports(runtime.type)) return false
        return runnerProvider().isAvailable(requireRootless = requiresRootless(record))
    }

    internal fun requiresRootless(record: Plugin2Record): Boolean =
        if (record.trustTier == PluginTrustTier.THIRD_PARTY_IMPORTED) true else defaultRootlessForTrusted

    override suspend fun invoke(
        invocation: Plugin2BackendInvocation,
        hostBridge: suspend (method: String, params: JSONObject) -> JSONObject,
    ): JSONObject = withContext(Dispatchers.IO) {
        val record = invocation.record
        val runtime = invocation.runtime
        require(supports(runtime.type)) { "Ubuntu 后端不支持的运行时：${runtime.type}" }
        verifyCurrent(record)

        if (runtime.resident && !invocation.isolatedExport && residentPool != null) {
            try {
                return@withContext residentPool.invoke(invocation, hostBridge)
            } catch (launchFailure: ResidentDaemonLaunchException) {
                appendLog(
                    record.id,
                    "WARN",
                    "常驻进程不可用（${launchFailure.code}），已回退单次执行：${launchFailure.message}",
                )
            }
        }

        val requireRootless = requiresRootless(record)
        val runner = runnerProvider()
        if (!runner.isAvailable(requireRootless = requireRootless)) {
            throw Plugin2LinuxUnavailable(
                "Ubuntu 24.04 运行环境未就绪，请先在 Linux 环境中完成初始化（requireRootless=$requireRootless）",
                "PLUGIN2_LINUX_UNAVAILABLE",
            )
        }

        val installDir = File(record.installDir).canonicalFile
        val entryFile = record.resolveInstallFile(runtime.entry)
        if (!entryFile.isFile || !entryFile.canRead()) {
            throw Plugin2InvocationDenied("插件运行入口不可用", "PLUGIN2_TOOL_ENTRY_UNAVAILABLE")
        }

        val cacheParent = cacheRootProvider().apply { mkdirs() }
        val stagingRoot = Files.createTempDirectory(cacheParent.toPath(), "p2-ubuntu-").toFile()
        val stagedCodeDir = File(stagingRoot, "code").apply { mkdirs() }
        val dataDir = dataDirProvider(record.id).apply { mkdirs() }
        val isThirdParty = record.trustTier == PluginTrustTier.THIRD_PARTY_IMPORTED
        val rpcId = rpcSeq.getAndIncrement()
        val preferences = preferencesProvider(record, invocation.isolatedExport)
        val rpcEnvelope = buildRpcRequest(rpcId, invocation.handler, invocation.args, preferences)

        val reverseBridge = Plugin2ReverseHostBridge(
            isolatedExport = invocation.isolatedExport,
            hostBridge = hostBridge,
            networkUrlValidator = if (isThirdParty) { url -> networkUrlValidator(record, url) } else null,
        )
        try {
            copyPlugin2LinuxCode(installDir, stagedCodeDir)
            val stagedEntry = File(stagedCodeDir, runtime.entry).canonicalFile
            require(stagedEntry.toPath().startsWith(stagedCodeDir.canonicalFile.toPath()) && stagedEntry.isFile) {
                "插件运行入口越界或无效"
            }

            val env = buildMap {
                put("NEXO_PLUGIN_ID", record.id)
                put("NEXO_PLUGIN_VERSION", record.version)
                put("NEXO_PLUGIN_TRUST_TIER", record.trustTier.wireValue)
                put("NEXO_PLUGIN_HANDLER", invocation.handler)
                put("NEXO_PLUGIN_RPC_ID", rpcId.toString())
                put("NEXO_PLUGIN_RPC_REQUEST", rpcEnvelope.toString())
                put("NEXO_PLUGIN_DATA_DIR", GUEST_DATA_MOUNT)
                put("NEXO_PLUGIN_ISOLATED_EXPORT", invocation.isolatedExport.toString())
                if (!invocation.isolatedExport) {
                    put("NEXO_PLUGIN_BRIDGE_URL", reverseBridge.url)
                    put("NEXO_PLUGIN_BRIDGE_TOKEN", reverseBridge.token)
                }
                if (isThirdParty) {
                    val proxyTarget = if (invocation.isolatedExport) "http://127.0.0.1:9" else reverseBridge.proxyUrl
                    put("NEXO_PLUGIN_NETWORK_RESTRICTED", "1")
                    put("HTTP_PROXY", proxyTarget)
                    put("HTTPS_PROXY", proxyTarget)
                    put("ALL_PROXY", proxyTarget)
                    put("http_proxy", proxyTarget)
                    put("https_proxy", proxyTarget)
                    put("all_proxy", proxyTarget)
                    put("NO_PROXY", "127.0.0.1,localhost")
                    put("no_proxy", "127.0.0.1,localhost")
                    put("NODE_USE_ENV_PROXY", "1")
                }
            }

            val request = UbuntuSubprocessRequest(
                command = buildGuestInvocationCommand(runtime),
                workDir = GUEST_CODE_MOUNT,
                env = env,
                timeoutMs = invocation.timeoutMs.coerceIn(
                    UbuntuSubprocessRequest.MIN_TIMEOUT_MS,
                    UbuntuSubprocessRequest.MAX_TIMEOUT_MS,
                ),
                maxOutputBytes = MAX_RPC_OUTPUT_BYTES,
                requireRootless = requireRootless,
                extraReadOnlyMounts = mapOf(stagedCodeDir.absolutePath to GUEST_CODE_MOUNT),
                extraWritableMounts = mapOf(dataDir.absolutePath to GUEST_DATA_MOUNT),
                isolateFromHostStorage = isThirdParty,
                restrictDirectNetwork = isThirdParty,
            )
            verifyCurrent(record)
            val result = runner.run(request)
            reverseBridge.consumeEscalatedFailure()?.let { throw it }
            parseSubprocessResult(record.id, rpcId, invocation.timeoutMs, result)
        } finally {
            reverseBridge.close()
            stagingRoot.deleteRecursively()
        }
    }

    override fun stopPlugin(pluginId: String) {
        residentPool?.stopPlugin(pluginId)
    }

    override fun stopAll() {
        residentPool?.evictAll()
    }

    internal fun buildGuestInvocationCommand(runtime: Plugin2RuntimeRef): List<String> {
        val targetArgs = runtime.command ?: when (runtime.type) {
            Plugin2RuntimeTypes.PYTHON -> listOf("python3", "-u", "./${runtime.entry}")
            else -> listOf("node", "./${runtime.entry}")
        }
        val execLine = targetArgs.joinToString(" ", transform = ::shellQuote)
        val script = "cd ${shellQuote(GUEST_CODE_MOUNT)} && printf '%s\\n' \"\$NEXO_PLUGIN_RPC_REQUEST\" | $execLine"
        return listOf("sh", "-c", script)
    }

    private fun parseSubprocessResult(
        pluginId: String,
        rpcId: Int,
        timeoutMs: Long,
        result: UbuntuSubprocessResult,
    ): JSONObject {
        result.stderr.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { line ->
            appendLog(pluginId, "STDERR", line)
        }
        if (result.timedOut) {
            throw Plugin2InvocationDenied("Ubuntu 插件执行超时（${timeoutMs}ms）", "PLUGIN2_TIMEOUT")
        }
        if (result.exitCode == 126 || result.exitCode == 127 ||
            result.stderr.contains("UBUNTU_ENVIRONMENT_NOT_READY") ||
            result.stderr.contains("PROOT_UNAVAILABLE") ||
            result.stderr.contains("ROOTLESS_BACKEND_REQUIRED")
        ) {
            throw Plugin2LinuxUnavailable(
                "Ubuntu 24.04 运行环境不可用：${result.stderr.trim().ifBlank { "exit=${result.exitCode}" }}",
                "PLUGIN2_LINUX_UNAVAILABLE",
            )
        }

        var matchedReply: JSONObject? = null
        result.stdout.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return@forEach
            if (!trimmed.startsWith("{")) {
                appendLog(pluginId, "STDOUT", trimmed)
                return@forEach
            }
            val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
            if (parsed == null) {
                appendLog(pluginId, "STDOUT", trimmed)
                return@forEach
            }
            if (parsed.optInt("id", -1) == rpcId && (parsed.has("result") || parsed.has("error"))) {
                matchedReply = parsed
            } else if (matchedReply == null && parsed.optString("jsonrpc") == "2.0" && (parsed.has("result") || parsed.has("error"))) {
                matchedReply = parsed
            } else {
                appendLog(pluginId, "STDOUT", trimmed)
            }
        }

        val reply = matchedReply
        if (reply != null) {
            if (reply.has("error") && !reply.isNull("error")) {
                val errObj = reply.optJSONObject("error")
                val errMsg = errObj?.optString("message")?.takeIf(String::isNotBlank)
                    ?: reply.opt("error")?.toString().orEmpty().ifBlank { "PLUGIN2_RPC_ERROR" }
                error(errMsg)
            }
            if (result.exitCode != 0) {
                error("Ubuntu 插件异常退出（exit=${result.exitCode}）：${result.stderr.trim().take(240)}")
            }
            return normalizePlugin2RpcResult(reply.opt("result"))
        }

        if (result.exitCode != 0) {
            val detail = result.stderr.trim().ifBlank { result.stdout.trim() }.take(300)
            error("Ubuntu 插件执行失败（exit=${result.exitCode}）：$detail")
        }
        error("PLUGIN2_RPC_RESPONSE_MISSING")
    }

    companion object {
        const val GUEST_CODE_MOUNT: String = "/nexo-plugin-code"
        const val GUEST_DATA_MOUNT: String = "/nexo-plugin-data"
        private const val MAX_RPC_OUTPUT_BYTES: Int = 512 * 1024

        internal fun defaultThirdPartyNetworkValidator(record: Plugin2Record, rawUrl: String) {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull()
                ?: throw Plugin2InvocationDenied("请求地址无效：$rawUrl", "PLUGIN2_NETWORK_URL_INVALID")
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.takeIf(String::isNotBlank)
                ?: throw Plugin2InvocationDenied("请求地址缺少主机名", "PLUGIN2_NETWORK_URL_INVALID")
            if (record.trustTier.isThirdParty && scheme != "https") {
                throw Plugin2InvocationDenied("第三方插件仅允许通过 HTTPS 访问已声明域名", "PLUGIN2_HTTPS_REQUIRED")
            }
            val fence = PluginRuntimeFence(
                trustTier = record.trustTier,
                allowedDomains = record.manifest.network.allowedDomains.toSet(),
            )
            if (!fence.isDomainAllowed(host)) {
                throw Plugin2InvocationDenied(
                    "目标域名未在插件声明白名单中或属于受限内网地址：$host",
                    "PLUGIN2_DOMAIN_NOT_DECLARED",
                )
            }
        }

        fun buildRpcRequest(
            id: Int,
            handler: String,
            args: JSONObject,
            preferences: JSONObject,
        ): JSONObject = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", "plugin.invoke")
            .put(
                "params",
                JSONObject()
                    .put("handler", handler)
                    .put("args", args)
                    .put("preferences", preferences),
            )
    }
}
