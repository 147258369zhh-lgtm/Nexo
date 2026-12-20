package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.os.Build
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Loopback-only (`127.0.0.1`), per-session Bearer-token-authenticated HTTP bridge allowing
 * Nexo's integrated static `adb` binary (in both Android Terminal and Linux PRoot/Chroot) to
 * list and execute commands over Nexo's already-paired [WirelessAdbRuntime] session.
 */
class NexoLocalAdbBridgeServer private constructor(
    private val appContext: Context,
) {
    private val token: String = ByteArray(32).also { SecureRandom().nextBytes(it) }.let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }
    private var executor: ExecutorService? = null
    private var serverSocket: ServerSocket? = null
    private var port: Int = 0
    private var leases = 0
    private var lastActivity = System.nanoTime()
    private val clients = mutableSetOf<Socket>()

    @Synchronized
    private fun ensureStarted(): NexoLocalAdbBridgeServer {
        if (serverSocket?.isClosed == false) return this
        val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress()).apply { soTimeout = 1_000 }
        val worker = Executors.newCachedThreadPool { r ->
            Thread(r, "nexo-adb-bridge").apply { isDaemon = true }
        }
        serverSocket = socket
        port = socket.localPort
        executor = worker
        lastActivity = System.nanoTime()
        worker.execute { acceptLoop(socket, worker) }
        return this
    }

    @Synchronized
    fun env(): Map<String, String> {
        if (port <= 0) return emptyMap()
        return mapOf(
            "NEXO_ADB_BRIDGE_PORT" to port.toString(),
            "NEXO_ADB_BRIDGE_TOKEN" to token,
        )
    }

    @Synchronized
    private fun acquire(): AutoCloseable {
        ensureStarted()
        leases++
        val closed = AtomicBoolean(false)
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) synchronized(this) {
                leases--
                lastActivity = System.nanoTime()
            }
        }
    }

    @Synchronized
    private fun stop() {
        serverSocket?.close()
        serverSocket = null
        port = 0
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        executor?.shutdownNow()
        executor = null
    }

    private fun acceptLoop(server: ServerSocket, worker: ExecutorService) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                synchronized(this) {
                    if (serverSocket === server && leases == 0 && clients.isEmpty() &&
                        System.nanoTime() - lastActivity >= IDLE_TIMEOUT_NANOS) stop()
                }
                continue
            } catch (_: java.io.IOException) {
                break
            }
            synchronized(this) {
                if (serverSocket !== server) {
                    client.close()
                } else {
                    clients.add(client)
                    lastActivity = System.nanoTime()
                    worker.execute {
                        try {
                            handleClient(client)
                        } finally {
                            synchronized(this) {
                                clients.remove(client)
                                lastActivity = System.nanoTime()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { conn ->
            conn.soTimeout = 15_000
            val input = BufferedInputStream(conn.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore('?')
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            val auth = headers["authorization"].orEmpty()
            if (auth != "Bearer $token") {
                writeJson(conn, 401, JSONObject().put("ok", false).put("errorCode", "UNAUTHORIZED"))
                return
            }
            when {
                method == "GET" && path == "/v1/devices" -> {
                    val snap = runCatching { WirelessAdbRuntime.connectionSnapshot(appContext) }.getOrNull()
                    val body = JSONObject()
                        .put("paired", snap?.paired == true)
                        .put("enabled", snap?.enabled == true)
                        .put("connected", snap?.connected == true)
                        .put("serial", "nexo-local-wireless")
                        .put("model", Build.MODEL.orEmpty().ifBlank { "Android" })
                        .put("reason", snap?.unavailableReason?.code.orEmpty())
                    writeJson(conn, 200, body)
                }
                method == "POST" && path == "/v1/shell" -> {
                    val contentLen = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65_536) ?: 0
                    val bodyBytes = ByteArray(contentLen)
                    var off = 0
                    while (off < contentLen) {
                        val n = input.read(bodyBytes, off, contentLen - off)
                        if (n <= 0) break
                        off += n
                    }
                    val reqJson = runCatching { JSONObject(String(bodyBytes, 0, off, StandardCharsets.UTF_8)) }.getOrNull()
                    val command = reqJson?.optString("command").orEmpty()
                    val execOut = reqJson?.optBoolean("execOut", false) == true
                    val res = WirelessAdbRuntime.executeBridgeShell(appContext, command, execOut)
                    val outText = String(res.stdout, StandardCharsets.UTF_8)
                    val errText = String(res.stderr, StandardCharsets.UTF_8).ifBlank { if (res.ok) "" else res.errorCode }
                    val resp = JSONObject()
                        .put("ok", res.ok)
                        .put("exitCode", res.exitCode ?: if (res.ok) 0 else 1)
                        .put("stdout", outText)
                        .put("stderr", errText)
                        .put("errorCode", res.errorCode)
                    writeJson(conn, 200, resp)
                }
                else -> writeJson(conn, 404, JSONObject().put("ok", false).put("errorCode", "NOT_FOUND"))
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) out.write(b)
            if (out.size() > 8192) break
            b = input.read()
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun writeJson(socket: Socket, code: Int, json: JSONObject) {
        val payload = json.toString().toByteArray(StandardCharsets.UTF_8)
        val status = when (code) {
            200 -> "200 OK"
            401 -> "401 Unauthorized"
            else -> "404 Not Found"
        }
        val header = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(header.toByteArray(StandardCharsets.US_ASCII))
        out.write(payload)
        out.flush()
    }

    companion object {
        private const val IDLE_TIMEOUT_NANOS = 60_000_000_000L
        @Volatile private var instance: NexoLocalAdbBridgeServer? = null

        private fun available(context: Context): Boolean {
            val snapshot = WirelessAdbRuntime.connectionSnapshot(context)
            return snapshot.enabled && snapshot.paired
        }

        private fun get(context: Context): NexoLocalAdbBridgeServer = synchronized(this) {
            instance ?: NexoLocalAdbBridgeServer(context.applicationContext).also { instance = it }
        }

        fun envForContext(context: Context): Map<String, String> =
            if (available(context)) get(context).ensureStarted().env() else emptyMap()

        fun acquireForContext(context: Context): AutoCloseable? =
            if (available(context)) get(context).acquire() else null

        fun stopForProcess() {
            synchronized(this) { instance?.stop() }
        }
    }
}
