package io.github.mangi.nexo.agent.gateway

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import org.json.JSONObject

internal object GatewayHttpWire {
    data class HttpRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    fun readRequest(socket: Socket, allowLan: Boolean = false): HttpRequest? {
        val stream = BufferedInputStream(socket.getInputStream())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        val headerBytes = ByteArrayOutputStream()
        var marker = 0
        while (marker != HEADER_END) {
            if (headerBytes.size() >= MAX_HEADER_BYTES || System.nanoTime() > deadline) {
                sendJson(socket, 431, error("invalid_request_error", "Request headers exceed the limit")); return null
            }
            val byte = stream.read()
            if (byte < 0) return null
            if (byte !in 32..126 && byte != 13 && byte != 10 && byte != 9) {
                sendJson(socket, 400, error("invalid_request_error", "Malformed request headers")); return null
            }
            marker = (marker shl 8) or byte
            headerBytes.write(byte)
        }
        val lines = headerBytes.toString("US-ASCII").dropLast(4).split("\r\n")
        val first = lines.firstOrNull()?.split(' ') ?: return null
        if (first.size != 3 || first[2] != "HTTP/1.1" || !first[0].matches(Regex("[A-Z]{3,8}")) ||
            !first[1].startsWith('/') || first[1].contains('?') || first[1].contains('#')) {
            sendJson(socket, 400, error("invalid_request_error", "Malformed request line")); return null
        }
        val fields = linkedMapOf<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) { sendJson(socket, 400, error("invalid_request_error", "Malformed request header")); return null }
            val name = line.substring(0, colon).lowercase()
            val value = line.substring(colon + 1).trim()
            if (!HEADER_NAME.matches(name) || value.any { it.code < 32 && it != '\t' } || fields.put(name, value) != null) {
                sendJson(socket, 400, error("invalid_request_error", "Duplicate or invalid request header")); return null
            }
        }
        if (!NexoGatewayNetwork.allowedHost(fields["host"].orEmpty(), socket.localPort, allowLan)) {
            sendJson(socket, 403, error("invalid_request_error", "Host is not allowed")); return null
        }
        if (fields.keys.any { it in setOf("origin", "transfer-encoding", "content-encoding", "expect") }) {
            sendJson(socket, 403, error("invalid_request_error", "Unsupported request headers")); return null
        }
        if (first[0] == "GET") return HttpRequest(first[0], first[1], fields, byteArrayOf())
        if (first[0] != "POST") { sendJson(socket, 405, error("invalid_request_error", "Method not allowed"), mapOf("Allow" to "GET, POST")); return null }
        val length = fields["content-length"]?.toIntOrNull()
            ?: run { sendJson(socket, 411, error("invalid_request_error", "Content-Length is required")); return null }
        if (length !in 1..bodyLimit()) { sendJson(socket, 413, error("invalid_request_error", "Request body exceeds the device limit")); return null }
        val payload = ByteArray(length)
        var offset = 0
        while (offset < length) {
            if (System.nanoTime() > deadline) { sendJson(socket, 408, error("invalid_request_error", "Request body timed out")); return null }
            val count = stream.read(payload, offset, length - offset)
            if (count <= 0) { sendJson(socket, 400, error("invalid_request_error", "Incomplete request body")); return null }
            offset += count
        }
        return HttpRequest(first[0], first[1], fields, payload)
    }

    fun parseJson(bytes: ByteArray): JSONObject {
        val text = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { throw GatewayRequestException(400, "invalid_request_error", "Request body must be UTF-8 JSON") }
        if (!boundedDepth(text)) throw GatewayRequestException(400, "invalid_request_error", "JSON nesting exceeds the limit")
        return try { JSONObject(text) } catch (_: Exception) {
            throw GatewayRequestException(400, "invalid_request_error", "Malformed JSON request")
        }
    }

    fun sendJson(socket: Socket, status: Int, value: JSONObject, extra: Map<String, String> = emptyMap()) {
        if (socket.isClosed) return
        val bytes = value.toString().toByteArray(StandardCharsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 408 -> "Request Timeout"; 411 -> "Length Required"; 413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"; 429 -> "Too Many Requests"; 431 -> "Request Header Fields Too Large"
            501 -> "Not Implemented"; else -> "Bad Gateway"
        }
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\nContent-Type: application/json; charset=utf-8\r\n")
            append("Connection: close\r\nCache-Control: no-store\r\n")
            extra.forEach { (key, value) -> append(key).append(": ").append(value).append("\r\n") }
            append("Content-Length: ").append(bytes.size).append("\r\n\r\n")
        }
        runCatching { socket.getOutputStream().apply { write(header.toByteArray(StandardCharsets.US_ASCII)); write(bytes); flush() } }
    }

    fun error(type: String, message: String) = JSONObject().put("error", JSONObject()
        .put("message", message).put("type", type))

    private const val MAX_HEADER_BYTES = 12_288
    private const val HEADER_END = 0x0D0A0D0A
    private const val MiB = 1024 * 1024
    private val HEADER_NAME = Regex("[a-z0-9-]+")

    private fun bodyLimit(): Int = Runtime.getRuntime().maxMemory().div(64L).toInt().coerceIn(2 * MiB, 8 * MiB)

    private fun boundedDepth(value: String): Boolean {
            var depth = 0; var quoted = false; var escaped = false
            for (char in value) {
                if (escaped) escaped = false
                else if (quoted && char == '\\') escaped = true
                else if (char == '"') quoted = !quoted
                else if (!quoted && (char == '{' || char == '[')) { if (++depth > 24) return false }
                else if (!quoted && (char == '}' || char == ']')) { if (--depth < 0) return false }
            }
            return depth == 0 && !quoted
        }
}
