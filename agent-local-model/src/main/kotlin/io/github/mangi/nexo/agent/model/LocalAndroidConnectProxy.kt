package io.github.mangi.nexo.agent.model

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.Executors
import okhttp3.Dns

/**
 * Lightweight loopback HTTP/HTTPS CONNECT proxy backed by Android's `Dns.SYSTEM` and system
 * sockets so the Go Magpie child process automatically inherits Android Private DNS & VPN routing.
 */
object LocalAndroidConnectProxy {
    private val lock = Any()
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "nexo-magpie-net").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    private val clients = mutableSetOf<Socket>()
    private val upstreams = mutableMapOf<Socket, Socket>()

    fun stop() = synchronized(lock) {
        val server = serverSocket
        serverSocket = null
        boundPort = -1
        server?.close()
        clients.toList().forEach { it.close() }
        clients.clear()
        upstreams.values.forEach { it.close() }
        upstreams.clear()
    }

    fun ensureStarted(): Int {
        val current = serverSocket
        if (current != null && !current.isClosed && boundPort > 0) return boundPort
        synchronized(lock) {
            val again = serverSocket
            if (again != null && !again.isClosed && boundPort > 0) return boundPort
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            serverSocket = server
            boundPort = server.localPort
            workers.submit { acceptLoop(server) }
            return boundPort
        }
    }

    fun proxyUrl(): String = "http://127.0.0.1:${ensureStarted()}"

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            if (!client.inetAddress.isLoopbackAddress) {
                runCatching { client.close() }
                continue
            }
            synchronized(lock) {
                if (serverSocket !== server) {
                    client.close()
                } else {
                    clients += client
                    workers.submit {
                        try {
                            handleClient(client)
                        } finally {
                            synchronized(lock) { clients.remove(client) }
                        }
                    }
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            val headerBlock = readHeaderBlock(input) ?: return
            val lines = headerBlock.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(' ')
            if (requestLine.size < 3) return
            val method = requestLine[0].uppercase()
            val target = requestLine[1]

            if (method == "CONNECT") {
                val hostPort = target.trim()
                val lastColon = hostPort.lastIndexOf(':')
                val host = (if (lastColon > 0) hostPort.substring(0, lastColon) else hostPort)
                    .removeSurrounding("[", "]")
                val port = if (lastColon > 0) hostPort.substring(lastColon + 1).toIntOrNull() ?: 443 else 443
                val upstream = dialSystem(client, host, port) ?: run {
                    output.write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".toByteArray())
                    output.flush()
                    return
                }
                client.soTimeout = 0
                upstream.soTimeout = 0
                output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                output.flush()
                relayBidirectional(input, output, upstream)
                return
            }

            val uri = runCatching { URI(target) }.getOrNull() ?: return
            val host = uri.host?.removeSurrounding("[", "]") ?: return
            val port = if (uri.port > 0) uri.port else if (uri.scheme.equals("https", true)) 443 else 80
            val upstream = dialSystem(client, host, port) ?: run {
                output.write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return
            }
            client.soTimeout = 0
            upstream.soTimeout = 0
            val path = buildString {
                append(uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/")
                uri.rawQuery?.let { append('?').append(it) }
            }
            val rewritten = StringBuilder()
                .append(method).append(' ').append(path).append(' ').append(requestLine[2]).append("\r\n")
            lines.drop(1).forEach { headerLine ->
                if (headerLine.isNotEmpty() && !headerLine.startsWith("Proxy-", ignoreCase = true)) {
                    rewritten.append(headerLine).append("\r\n")
                }
            }
            rewritten.append("\r\n")
            val upOut = BufferedOutputStream(upstream.getOutputStream())
            upOut.write(rewritten.toString().toByteArray(Charsets.ISO_8859_1))
            upOut.flush()
            relayBidirectional(input, output, upstream)
        } catch (_: IOException) {
            // Closed or reset socket is expected during cancellation or idle expiry.
        } finally {
            val peer = synchronized(lock) { upstreams.remove(client) }
            runCatching { peer?.close() }
            runCatching { client.close() }
        }
    }

    private fun dialSystem(client: Socket, host: String, port: Int): Socket? {
        if (host.isBlank() || port !in 1..65535) return null
        val addresses = runCatching { Dns.SYSTEM.lookup(host) }.getOrNull().orEmpty()
        for (addr in addresses) {
            val socket = synchronized(lock) {
                if (client !in clients) return null
                Socket().also { upstreams[client] = it }
            }
            try {
                socket.connect(InetSocketAddress(addr, port), 10_000)
                return socket
            } catch (_: IOException) {
                runCatching { socket.close() }
            }
        }
        return null
    }

    private fun relayBidirectional(clientIn: InputStream, clientOut: OutputStream, upstream: Socket) {
        val upIn = upstream.getInputStream()
        val upOut = upstream.getOutputStream()
        val forward = workers.submit {
            copyStream(clientIn, upOut)
            runCatching { upstream.shutdownOutput() }
        }
        try {
            copyStream(upIn, clientOut)
            runCatching { clientOut.flush() }
        } finally {
            forward.cancel(false)
            runCatching { upstream.close() }
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = try {
                input.read(buf)
            } catch (_: IOException) {
                -1
            }
            if (n <= 0) break
            try {
                output.write(buf, 0, n)
                output.flush()
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun readHeaderBlock(input: InputStream): String? {
        val buf = ByteArray(16 * 1024)
        var size = 0
        var endState = 0
        while (size < buf.size) {
            val b = input.read()
            if (b < 0) return null
            buf[size++] = b.toByte()
            endState = (endState shl 8) or (b and 0xFF)
            if (endState == 0x0D0A0D0A) {
                return String(buf, 0, size - 4, Charsets.ISO_8859_1)
            }
        }
        return null
    }
}
