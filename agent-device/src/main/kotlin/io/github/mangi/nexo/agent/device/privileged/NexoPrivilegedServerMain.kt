package io.github.mangi.nexo.agent.device.privileged

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Looper
import android.os.Process
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcOp
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcRequest
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedRpcResponse
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.kernel.api.capabilitiesFor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified `app_process` privileged RPC daemon for both Tier 1 Root (`uid=0`) and
 * Tier 2 Wireless ADB (`uid=2000`).
 *
 * Security invariants:
 * - Bootstrap token is NEVER read from argv; it enters via stdin (Root) or an immediately
 *   unlinked `0600` `--boot-file` (Wireless ADB).
 * - Every RPC frame is validated against the 256-bit token in constant time.
 * - `LocalServerSocket` connections additionally verify kernel `peerCredentials.uid`.
 * - Idle timeout, parent-PID exit, or explicit `REVOKE` terminates the daemon immediately.
 */
object NexoPrivilegedServerMain {

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val uid = Process.myUid()
            val tier = PrivilegedTier.fromUid(uid)
            if (tier == null) {
                println(
                    PrivilegedRpcFraming.ERROR_PREFIX + JSONObject()
                        .put("code", "PRIVILEGED_UID_REQUIRED")
                        .put("uid", uid),
                )
                exitProcess(1)
            }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val config = readBootstrapConfig(args)
            val ops = AndroidPrivilegedSystemOps(uid = uid, tier = tier)
            try {
                val session = PrivilegedRpcServerSession(
                    config = config,
                    ops = ops,
                    pid = Process.myPid(),
                    bindLocalSocket = true,
                )
                session.start()
                println(PrivilegedRpcFraming.formatReadyLine(session.readyInfo))
                System.out.flush()
                session.awaitShutdown()
            } finally {
                runCatching { ops.close() }
            }
            exitProcess(0)
        } catch (t: Throwable) {
            println(
                PrivilegedRpcFraming.ERROR_PREFIX + JSONObject()
                    .put("code", "SERVER_STARTUP_FAILED")
                    .put("type", t.javaClass.simpleName)
                    .put("message", t.message.orEmpty().take(200)),
            )
            System.out.flush()
            exitProcess(1)
        }
    }

    fun readBootstrapConfig(args: Array<String>): PrivilegedBootstrapConfig {
        val bootIdx = args.indexOf("--boot-file")
        if (bootIdx >= 0 && bootIdx + 1 < args.size) {
            val file = File(args[bootIdx + 1])
            val content = try {
                require(file.isFile && file.length() in 2..MAX_BOOTSTRAP_BYTES) {
                    "Invalid bootstrap file"
                }
                file.readText(StandardCharsets.UTF_8)
            } finally {
                runCatching { file.delete() }
            }
            return PrivilegedRpcFraming.decodeBootstrapConfig(content)
        }
        val raw = readBoundedStdin(System.`in`, MAX_BOOTSTRAP_BYTES)
        require(raw.isNotBlank()) { "Bootstrap config missing from stdin" }
        return PrivilegedRpcFraming.decodeBootstrapConfig(raw)
    }

    private fun readBoundedStdin(input: InputStream, maxBytes: Int): String {
        val out = ByteArrayOutputStream(512)
        val buffer = ByteArray(512)
        while (out.size() < maxBytes) {
            val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.toByteArray().contains('\n'.code.toByte())) break
        }
        return out.toString(StandardCharsets.UTF_8.name()).lineSequence().firstOrNull().orEmpty().trim()
    }

    private const val MAX_BOOTSTRAP_BYTES = 8 * 1024
}

/**
 * Pure-JVM testable RPC dispatcher and loopback/local-socket server session.
 */
class PrivilegedRpcServerSession(
    private val config: PrivilegedBootstrapConfig,
    private val ops: PrivilegedSystemOperations,
    private val pid: Int = 0,
    private val bindLocalSocket: Boolean = false,
    private val maxFrameBytes: Int = PrivilegedRpcFraming.MAX_FRAME_BYTES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val watchdogIntervalMs: Long = 2_000L,
    private val isParentAlive: (Int) -> Boolean = { parentPid ->
        parentPid <= 0 || File("/proc/$parentPid").exists()
    },
) : AutoCloseable {

    private val startedAtMs = clockMs()
    private val lastActivityMs = AtomicLong(startedAtMs)
    private val running = AtomicBoolean(false)
    private val shutdownLatch = CountDownLatch(1)
    private val workers: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "nexo-priv-worker").apply { isDaemon = true }
    }

    @Volatile private var localServerSocket: LocalServerSocket? = null
    @Volatile private var tcpServerSocket: ServerSocket? = null
    @Volatile var readyInfo: PrivilegedReadyInfo = PrivilegedReadyInfo(
        uid = ops.uid,
        pid = pid,
        tier = ops.tier,
        transport = "none",
    )
        private set

    val isRunning: Boolean get() = running.get()

    fun start(): PrivilegedReadyInfo {
        check(running.compareAndSet(false, true)) { "Server session already started" }
        var boundSocketName = ""
        if (bindLocalSocket && config.socketName.isNotBlank()) {
            localServerSocket = runCatching { LocalServerSocket(config.socketName) }.getOrNull()
            if (localServerSocket != null) boundSocketName = config.socketName
        }
        var boundTcpPort = -1
        if (config.allowLoopbackFallback || localServerSocket == null) {
            val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            tcpServerSocket = server
            boundTcpPort = server.localPort
        }
        check(localServerSocket != null || tcpServerSocket != null) {
            "Failed to bind privileged server socket"
        }
        val transport = when {
            boundSocketName.isNotEmpty() && boundTcpPort > 0 -> "local_abstract+loopback_tcp"
            boundSocketName.isNotEmpty() -> "local_abstract"
            else -> "loopback_tcp"
        }
        readyInfo = PrivilegedReadyInfo(
            uid = ops.uid,
            pid = pid,
            tier = ops.tier,
            transport = transport,
            socketName = boundSocketName,
            tcpPort = boundTcpPort,
        )
        localServerSocket?.let { local ->
            workers.execute { acceptLocalLoop(local) }
        }
        tcpServerSocket?.let { tcp ->
            workers.execute { acceptTcpLoop(tcp) }
        }
        workers.execute { watchdogLoop() }
        return readyInfo
    }

    fun awaitShutdown() {
        shutdownLatch.await()
    }

    fun awaitShutdown(timeoutMs: Long): Boolean =
        shutdownLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

    override fun close() {
        shutdown()
    }

    fun shutdown() {
        if (!running.compareAndSet(true, false)) return
        runCatching { localServerSocket?.close() }
        runCatching { tcpServerSocket?.close() }
        workers.shutdownNow()
        shutdownLatch.countDown()
    }

    private fun acceptLocalLoop(server: LocalServerSocket) {
        while (running.get()) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            workers.execute { handleLocalClient(client) }
        }
    }

    private fun handleLocalClient(client: LocalSocket) {
        client.use { socket ->
            if (config.expectedClientUid > 0) {
                val peerUid = runCatching { socket.peerCredentials.uid }.getOrDefault(-1)
                if (peerUid != config.expectedClientUid && peerUid != 0) return
            }
            serveStream(socket.inputStream, socket.outputStream)
        }
    }

    private fun acceptTcpLoop(server: ServerSocket) {
        while (running.get()) {
            val client = runCatching { server.accept() }.getOrNull() ?: break
            workers.execute { handleTcpClient(client) }
        }
    }

    private fun handleTcpClient(client: Socket) {
        client.use { socket ->
            socket.tcpNoDelay = true
            serveStream(socket.getInputStream(), socket.getOutputStream())
        }
    }

    private fun serveStream(input: InputStream, output: OutputStream) {
        while (running.get()) {
            val rawFrame = try {
                PrivilegedRpcFraming.readFrame(input, maxFrameBytes) ?: break
            } catch (io: IOException) {
                if (running.get()) {
                    runCatching {
                        val err = PrivilegedRpcResponse(
                            requestId = "",
                            ok = false,
                            code = "FRAME_ERROR",
                            message = io.message.orEmpty().take(160),
                            uid = ops.uid,
                        )
                        PrivilegedRpcFraming.writeFrame(output, PrivilegedRpcFraming.encodeResponse(err))
                    }
                }
                break
            }
            val request = try {
                PrivilegedRpcFraming.decodeRequest(rawFrame)
            } catch (t: Throwable) {
                val err = PrivilegedRpcResponse(
                    requestId = "",
                    ok = false,
                    code = "MALFORMED_REQUEST",
                    message = t.message.orEmpty().take(160),
                    uid = ops.uid,
                )
                runCatching { PrivilegedRpcFraming.writeFrame(output, PrivilegedRpcFraming.encodeResponse(err)) }
                continue
            }
            val (response, shouldStop) = dispatch(request)
            runCatching {
                PrivilegedRpcFraming.writeFrame(output, PrivilegedRpcFraming.encodeResponse(response))
            }.onFailure { break }
            if (shouldStop) {
                shutdown()
                break
            }
        }
    }

    fun dispatch(request: PrivilegedRpcRequest): Pair<PrivilegedRpcResponse, Boolean> {
        val started = clockMs()
        if (!PrivilegedRpcFraming.constantTimeTokenEquals(config.token, request.token)) {
            return PrivilegedRpcResponse(
                requestId = request.requestId,
                ok = false,
                code = "UNAUTHORIZED",
                message = "Token verification failed",
                uid = ops.uid,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
            ) to false
        }
        lastActivityMs.set(started)
        val requiredCap = request.op.requiredCapability
        if (requiredCap != null && requiredCap !in capabilitiesFor(ops.tier)) {
            return PrivilegedRpcResponse(
                requestId = request.requestId,
                ok = false,
                code = "CAPABILITY_UNSUPPORTED",
                message = "${requiredCap.name} requires ${PrivilegedTier.TIER_1_ROOT.wireName}",
                uid = ops.uid,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
            ) to false
        }
        return when (request.op) {
            PrivilegedRpcOp.PING -> PrivilegedRpcResponse(
                requestId = request.requestId,
                ok = true,
                code = "PONG",
                uid = ops.uid,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
                payload = mapOf(
                    "tier" to ops.tier.wireName,
                    "pid" to pid.toString(),
                    "capabilities" to capabilitiesFor(ops.tier).joinToString(",") { it.name },
                ),
            ) to false
            PrivilegedRpcOp.HEARTBEAT -> PrivilegedRpcResponse(
                requestId = request.requestId,
                ok = true,
                code = "ALIVE",
                uid = ops.uid,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
                payload = mapOf("uptime_ms" to (clockMs() - startedAtMs).coerceAtLeast(0L).toString()),
            ) to false
            PrivilegedRpcOp.REVOKE -> PrivilegedRpcResponse(
                requestId = request.requestId,
                ok = true,
                code = "REVOKED",
                message = "Server shutting down on revoke",
                uid = ops.uid,
                latencyMs = (clockMs() - started).coerceAtLeast(0L),
            ) to true
            else -> dispatchSystemOp(request, started) to false
        }
    }

    private fun dispatchSystemOp(request: PrivilegedRpcRequest, started: Long): PrivilegedRpcResponse {
        val p = request.params
        val displayId = p["display_id"]?.toIntOrNull() ?: 0
        return when (request.op) {
            PrivilegedRpcOp.SCREENSHOT -> {
                val (png, errCode) = ops.captureScreenshotPng(displayId)
                if (png != null && png.isNotEmpty()) {
                    PrivilegedRpcResponse(
                        requestId = request.requestId,
                        ok = true,
                        code = "OK",
                        uid = ops.uid,
                        latencyMs = (clockMs() - started).coerceAtLeast(0L),
                        payload = mapOf("bytes" to png.size.toString(), "display_id" to displayId.toString()),
                        binaryBase64 = PrivilegedRpcFraming.encodeBase64(png),
                    )
                } else {
                    PrivilegedRpcResponse(
                        requestId = request.requestId,
                        ok = false,
                        code = errCode.ifBlank { "SCREENSHOT_FAILED" },
                        uid = ops.uid,
                        latencyMs = (clockMs() - started).coerceAtLeast(0L),
                    )
                }
            }
            PrivilegedRpcOp.INPUT_TAP -> toRpcResponse(
                request.requestId, started,
                ops.injectTap(displayId, p["x"]?.toIntOrNull() ?: -1, p["y"]?.toIntOrNull() ?: -1),
            )
            PrivilegedRpcOp.INPUT_LONG_PRESS -> toRpcResponse(
                request.requestId, started,
                ops.injectLongPress(
                    displayId,
                    p["x"]?.toIntOrNull() ?: -1,
                    p["y"]?.toIntOrNull() ?: -1,
                    p["duration_ms"]?.toIntOrNull() ?: 650,
                ),
            )
            PrivilegedRpcOp.INPUT_SWIPE -> toRpcResponse(
                request.requestId, started,
                ops.injectSwipe(
                    displayId,
                    p["x1"]?.toIntOrNull() ?: -1,
                    p["y1"]?.toIntOrNull() ?: -1,
                    p["x2"]?.toIntOrNull() ?: -1,
                    p["y2"]?.toIntOrNull() ?: -1,
                    p["duration_ms"]?.toIntOrNull() ?: 300,
                ),
            )
            PrivilegedRpcOp.INPUT_KEY -> toRpcResponse(
                request.requestId, started,
                ops.injectKey(displayId, p["key_code"]?.toIntOrNull() ?: 0, p["meta_state"]?.toIntOrNull() ?: 0),
            )
            PrivilegedRpcOp.INPUT_TEXT -> toRpcResponse(
                request.requestId, started,
                ops.injectText(displayId, p["text"].orEmpty()),
            )
            PrivilegedRpcOp.QUERY_TOP_ACTIVITY -> {
                val info = ops.queryTopActivity(displayId)
                PrivilegedRpcResponse(
                    requestId = request.requestId,
                    ok = info.isNotEmpty(),
                    code = if (info.isNotEmpty()) "OK" else "UNAVAILABLE",
                    payload = info,
                    uid = ops.uid,
                    latencyMs = (clockMs() - started).coerceAtLeast(0L),
                )
            }
            PrivilegedRpcOp.QUERY_TASKS -> {
                val filterDisplay = p["display_id"]?.toIntOrNull()
                val tasks = ops.queryTasks(filterDisplay)
                val arr = JSONArray()
                tasks.forEach { t ->
                    arr.put(
                        JSONObject()
                            .put("task_id", t.taskId)
                            .put("display_id", t.displayId)
                            .put("package_name", t.packageName)
                            .put("top_activity", t.topActivity)
                            .put("visible", t.visible),
                    )
                }
                PrivilegedRpcResponse(
                    requestId = request.requestId,
                    ok = true,
                    code = "OK",
                    payload = mapOf("tasks_json" to arr.toString()),
                    uid = ops.uid,
                    latencyMs = (clockMs() - started).coerceAtLeast(0L),
                )
            }
            PrivilegedRpcOp.MOVE_TASK_TO_DISPLAY -> toRpcResponse(
                request.requestId, started,
                ops.moveTaskToDisplay(
                    taskId = p["task_id"]?.toIntOrNull() ?: -1,
                    targetDisplayId = p["target_display_id"]?.toIntOrNull() ?: 0,
                    sourceDisplayId = p["source_display_id"]?.toIntOrNull(),
                    packageName = p["package_name"],
                ),
            )
            PrivilegedRpcOp.PACKAGE_GRANT_PERMISSION -> toRpcResponse(
                request.requestId, started,
                ops.grantPermission(
                    p["package_name"].orEmpty(),
                    p["permission"].orEmpty(),
                    p["user_id"]?.toIntOrNull() ?: 0,
                ),
            )
            PrivilegedRpcOp.PACKAGE_INSTALL -> toRpcResponse(
                request.requestId, started,
                ops.installPackage(
                    p["apk_path"].orEmpty(),
                    p["replace_existing"]?.toBooleanStrictOrNull() ?: true,
                    p["grant_permissions"]?.toBooleanStrictOrNull() ?: false,
                ),
            )
            PrivilegedRpcOp.PACKAGE_QUERY -> {
                val pkgs = ops.queryPackages(p["filter"])
                PrivilegedRpcResponse(
                    requestId = request.requestId,
                    ok = true,
                    code = "OK",
                    payload = mapOf("packages" to pkgs.joinToString("\n")),
                    uid = ops.uid,
                    latencyMs = (clockMs() - started).coerceAtLeast(0L),
                )
            }
            PrivilegedRpcOp.EXEC_SHELL -> toRpcResponse(
                request.requestId, started,
                ops.execShell(
                    p["command"].orEmpty(),
                    p["timeout_ms"]?.toLongOrNull() ?: request.timeoutMs,
                    p["max_output_bytes"]?.toIntOrNull() ?: 256 * 1024,
                ),
            )
            else -> PrivilegedRpcResponse(
                requestId = request.requestId,
                ok = false,
                code = "UNSUPPORTED_OP",
                uid = ops.uid,
            )
        }
    }

    private fun toRpcResponse(
        requestId: String,
        started: Long,
        result: io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult,
    ): PrivilegedRpcResponse = PrivilegedRpcResponse(
        requestId = requestId,
        ok = result.ok,
        code = result.code,
        message = result.message,
        payload = result.extra + if (result.executor.isNotBlank()) mapOf("executor" to result.executor) else emptyMap(),
        uid = ops.uid,
        latencyMs = (clockMs() - started).coerceAtLeast(0L),
        outcomeUnknown = result.outcomeUnknown,
    )

    private fun watchdogLoop() {
        val sleepMs = watchdogIntervalMs.coerceIn(10L, 10_000L)
        while (running.get()) {
            try {
                if (shutdownLatch.await(sleepMs, TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break
            val idle = clockMs() - lastActivityMs.get()
            if (idle >= config.idleTimeoutMs) {
                shutdown()
                break
            }
            if (config.parentPid > 0 && !isParentAlive(config.parentPid)) {
                shutdown()
                break
            }
        }
    }
}
