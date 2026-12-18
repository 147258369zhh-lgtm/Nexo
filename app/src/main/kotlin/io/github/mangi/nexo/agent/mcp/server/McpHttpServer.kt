package io.github.mangi.nexo.agent.mcp.server

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Single-request connections only. No proxy headers, cookies, session ids or browser access. */
internal class McpHttpServer(
    private val dispatcher: McpServerDispatcher,
    private val authorized: (String) -> Boolean,
    private val audit: (String, String) -> Unit,
    private val onFailure: () -> Unit = {},
) : AutoCloseable {
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, 5, 10, TimeUnit.SECONDS, SynchronousQueue())
    private val limiter = McpAttemptLimit()
    @Volatile private var server: ServerSocket? = null

    @Synchronized fun start(address: InetAddress, port: Int, tls: SSLContext? = null): Int {
        check(server == null && !workers.isShutdown)
        require(address.isLoopbackAddress || (address.isSiteLocalAddress && tls != null))
        val listener = tls?.serverSocketFactory?.createServerSocket() ?: ServerSocket()
        try {
            if (listener is SSLServerSocket) {
                listener.enabledProtocols = listener.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            }
            listener.bind(InetSocketAddress(address, port), 8)
            server = listener
            kotlin.concurrent.thread(name = "nexo-mcp-listener", isDaemon = true) {
                try {
                    while (!listener.isClosed) {
                        val connection = listener.accept()
                        sockets += connection
                        try {
                            workers.execute {
                                try {
                                    connection.use { handle(it) }
                                } catch (_: Exception) {
                                    // The peer closed, timed out or supplied invalid TLS. Never record request bodies.
                                } finally { sockets -= connection }
                            }
                        } catch (_: java.util.concurrent.RejectedExecutionException) {
                            sockets -= connection
                            connection.close()
                        }
                    }
                } catch (_: Exception) {
                    if (!listener.isClosed) onFailure()
                }
            }
            return listener.localPort
        } catch (failure: Exception) {
            listener.close()
            throw failure
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 5000
        fun send(code: Int, payload: JSONObject? = null) {
            val data = payload?.toString()?.toByteArray() ?: byteArrayOf()
            val header = buildString {
                append("HTTP/1.1 $code ").append(if (code == 200) "OK" else "MCP").append("\r\n")
                append("Content-Type: application/json; charset=utf-8\r\nConnection: close\r\nCache-Control: no-store\r\n")
                if (code == 401) append("WWW-Authenticate: Bearer\r\n")
                if (code == 405) append("Allow: POST\r\n")
                if (code == 429) append("Retry-After: 60\r\n")
                append("Content-Length: ").append(data.size).append("\r\n\r\n")
            }
            socket.getOutputStream().apply { write(header.toByteArray()); write(data); flush() }
        }
        val stream = BufferedInputStream(socket.getInputStream())
        val deadline = System.nanoTime() + 8_000_000_000L
        val header = ByteArrayOutputStream()
        var marker = 0
        while (marker != 0x0D0A0D0A) {
            if (header.size() >= 12_288 || System.nanoTime() > deadline) return send(431)
            val b = stream.read()
            if (b == -1) return
            if (b !in 32..126 && b != 13 && b != 10) return send(400)
            marker = (marker shl 8) or b
            header.write(b)
        }
        val lines = header.toString("US-ASCII").dropLast(4).split("\r\n")
        if (lines.first() != "POST /mcp HTTP/1.1") return send(405)
        val fields = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val name = line.substringBefore(':').lowercase()
            if (':' !in line || !HEADER.matches(name) || fields.put(name, line.substringAfter(':').trim()) != null) return send(400)
        }
        val host = "${socket.localAddress.hostAddress}:${socket.localPort}"
        if (fields["host"] != host && !(socket.localAddress.isLoopbackAddress &&
            fields["host"] == "localhost:${socket.localPort}")) return send(403)
        if ("origin" in fields || "transfer-encoding" in fields || "content-encoding" in fields) return send(403)
        val source = socket.inetAddress.hostAddress.orEmpty()
        if (limiter.blocked(source)) return send(429)
        val auth = fields["authorization"].orEmpty()
        val key = auth.substringAfter(' ', "")
        if (!auth.startsWith("Bearer ", ignoreCase = true) || key.isBlank() || !authorized(key)) {
            limiter.failed(source)
            audit("auth", "鉴权失败")
            return send(401)
        }
        if (fields["content-type"]?.substringBefore(';')?.trim()?.lowercase() != "application/json") return send(415)
        val length = fields["content-length"]?.toIntOrNull() ?: return send(411)
        if (length !in 1..65_536) return send(413)
        val bytes = ByteArray(length)
        var total = 0
        while (total < length) {
            if (System.nanoTime() > deadline) return send(408)
            val count = stream.read(bytes, total, length - total)
            if (count <= 0) return send(400)
            total += count
        }
        val request = try {
            val raw = bytes.decodeToString(throwOnInvalidSequence = true)
            require(boundedDepth(raw))
            val json = kotlinx.serialization.json.Json.parseToJsonElement(raw)
            require(json is kotlinx.serialization.json.JsonObject)
            JSONObject(json.toString())
        } catch (_: Exception) { return send(400, McpServerDispatcher.rpcError(null, -32700, "Parse error")) }
        if (fields["mcp-method"]?.let { it != request.opt("method") } == true ||
            fields["mcp-name"]?.let { it != request.optJSONObject("params")?.opt("name") } == true) return send(400)
        val response = runBlocking {
            dispatcher.respond(request, fields["mcp-protocol-version"]) { server != null && authorized(key) }
        }
        if (response == null) send(202) else send(200, response)
    }

    @Synchronized override fun close() {
        val current = server
        server = null
        runCatching { current?.close() }
        workers.shutdownNow()
        sockets.forEach { runCatching { it.close() } }
    }

    companion object {
        private val HEADER = Regex("[a-z0-9-]+")
        private fun boundedDepth(json: String): Boolean {
            var depth = 0
            var quoted = false
            var escaped = false
            for (ch in json) {
                if (escaped) escaped = false
                else if (quoted && ch == '\\') escaped = true
                else if (ch == '"') quoted = !quoted
                else if (!quoted && (ch == '{' || ch == '[')) { if (++depth > 20) return false }
                else if (!quoted && (ch == '}' || ch == ']')) { if (--depth < 0) return false }
            }
            return depth == 0 && !quoted
        }
    }
}

internal class McpAttemptLimit(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val attempts = linkedMapOf<String, Pair<Long, Int>>()
    @Synchronized fun blocked(source: String): Boolean {
        attempts.entries.removeAll { now() - it.value.first >= 60_000 }
        return (attempts[source]?.second ?: 0) >= 5
    }
    @Synchronized fun failed(source: String) {
        if (source !in attempts && attempts.size >= 128) attempts.remove(attempts.keys.first())
        val (start, count) = attempts[source] ?: (now() to 0)
        attempts[source] = start to (count + 1)
    }
}
