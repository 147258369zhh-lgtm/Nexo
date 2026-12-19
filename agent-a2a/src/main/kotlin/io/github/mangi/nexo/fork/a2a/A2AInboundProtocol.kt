package io.github.mangi.nexo.fork.a2a

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Wire formatting and bounded input. Connection lifecycle and authorization remain in the host. */
class A2AInboundProtocol(
    private val port: Int,
    private val advertisedEndpointProvider: () -> String?,
    private val fallbackHostProvider: () -> String?,
) {
    fun writeEventStreamHeaders(output: java.io.BufferedOutputStream, origin: String?) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("Connection: close\r\n")
            append("A2A-Version: $A2A_PROTOCOL_VERSION\r\n")
            append("Access-Control-Allow-Origin: ${origin ?: "*"}\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        output.flush()
    }

    fun writeSseEvent(output: java.io.BufferedOutputStream, json: String) {
        output.write("data: ".toByteArray(Charsets.UTF_8))
        output.write(json.toByteArray(Charsets.UTF_8))
        output.write("\n\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    fun canonicalRpcMethod(method: String): String = when (method) {
        "SendMessage", "message/send" -> "SendMessage"
        "GetTask", "tasks/get" -> "GetTask"
        "CancelTask", "tasks/cancel" -> "CancelTask"
        "SendStreamingMessage", "message/stream" -> "SendStreamingMessage"
        "SubscribeToTask", "tasks/resubscribe" -> "SubscribeToTask"
        else -> method
    }

    fun agentCardJson(requestHost: String? = null): String {
        val endpoint = resolveAgentCardEndpoint(requestHost)
        val authRequirement = buildJsonObject { put("bearerAuth", kotlinx.serialization.json.JsonArray(emptyList())) }
        val card = A2AAgentCard(
            name = "Nexo on this device",
            description = "A private, token-protected A2A endpoint backed by Nexo's Runtime with persistent tasks.",
            supportedInterfaces = listOf(
                A2AAgentInterface(
                    url = endpoint,
                    protocolBinding = "JSONRPC",
                    protocolVersion = A2A_PROTOCOL_VERSION,
                ),
            ),
            provider = A2AAgentProvider(url = "https://api.github.com/repositories/1452204811", organization = "Nexo"),
            version = "1.0",
            capabilities = A2AAgentCapabilities(streaming = true, pushNotifications = false),
            securitySchemes = buildJsonObject {
                putJsonObject("bearerAuth") {
                    put("type", "http")
                    put("scheme", "bearer")
                }
            },
            securityRequirements = listOf(authRequirement),
            defaultInputModes = listOf("text/plain"),
            defaultOutputModes = listOf("text/plain"),
            skills = listOf(
                A2AAgentSkill(
                    id = "nexo-model-chat",
                    name = "Nexo model conversation",
                    description = "Submit a text task to Nexo's Runtime, then poll GetTask and CancelTask as needed.",
                    tags = listOf("chat", "assistant", "tasks", "private-network"),
                    examples = listOf("Summarize this incident and list the next checks."),
                    inputModes = listOf("text/plain"),
                    outputModes = listOf("text/plain"),
                ),
            ),
        )
        return A2A_JSON.encodeToString(card)
    }

    private fun resolveAgentCardEndpoint(requestHost: String?): String {
        advertisedEndpointProvider()
            ?.takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
            ?.let { return it }
        sanitizeRequestHostEndpoint(requestHost)?.let { return it }
        fallbackHostProvider()
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { host ->
                val formatted = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
                "http://$formatted:$port/a2a".takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
            }
            ?.let { return it }
        return "http://127.0.0.1:$port/a2a"
    }

    private fun sanitizeRequestHostEndpoint(requestHost: String?): String? {
        val raw = requestHost?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (raw.any { it.isWhitespace() || it.isISOControl() || it in "/?@#\\" }) return null
        val (hostPart, portPart) = if (raw.startsWith('[')) {
            val closeIdx = raw.indexOf(']')
            if (closeIdx <= 1) return null
            val h = raw.substring(1, closeIdx)
            val rest = raw.substring(closeIdx + 1)
            val p = when {
                rest.isEmpty() -> null
                rest.startsWith(':') -> rest.substring(1)
                else -> return null
            }
            h to p
        } else {
            val colon = raw.lastIndexOf(':')
            if (colon >= 0) {
                if (raw.indexOf(':') != colon) return null
                raw.substring(0, colon) to raw.substring(colon + 1)
            } else {
                raw to null
            }
        }
        if (hostPart.isBlank() || !isAllowedPrivateHttpHost(hostPart)) return null
        val resolvedPort = if (portPart != null) {
            portPart.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        } else {
            port
        }
        val formattedHost = if (hostPart.contains(':')) "[$hostPart]" else hostPart
        return "http://$formattedHost:$resolvedPort/a2a".takeIf(A2AInboundConfigStore::isValidAdvertisedEndpoint)
    }

    fun errorResponse(id: String?, code: Int, message: String): String =
        A2A_JSON.encodeToString(
            A2AJsonRpcResponse(
                id = id,
                error = A2AJsonRpcError(code = code, message = message),
            ),
        )

    fun extractRpcId(raw: String): String? = runCatching {
        A2A_JSON.parseToJsonElement(raw).let { element ->
            (element as? JsonObject)?.get("id")?.toString()?.trim('"')
        }
    }.getOrNull()

    fun readHeaders(input: InputStream): Map<String, String>? {
        val headers = linkedMapOf<String, String>()
        var total = 0
        while (true) {
            val line = readAsciiLine(input, MAX_LINE_BYTES) ?: return null
            total += line.toByteArray(Charsets.UTF_8).size + 2
            if (total > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) return headers
            if (line.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
            val separator = line.indexOf(':')
            if (separator <= 0) return null
            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            if (key.isEmpty() || key.any { it.isWhitespace() || it.isISOControl() }) return null
            if (value.any { it.isISOControl() && it != '\t' }) return null
            if (key == "content-length" && (value.isEmpty() || value.any { it !in '0'..'9' } || value.toIntOrNull() == null)) return null
            if (key in SINGLE_VALUE_HEADERS && key in headers) return null
            headers[key] = value
        }
    }

    fun readBody(input: InputStream, contentLength: Int?): ByteArray? {
        val length = contentLength ?: 0
        if (length < 0 || length > MAX_BODY_BYTES) return null
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(body, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return body
    }

    fun readAsciiLine(input: InputStream, limit: Int = MAX_LINE_BYTES): String? {
        val output = ByteArrayOutputStream()
        var previous = -1
        while (output.size() <= limit) {
            val current = input.read()
            if (current < 0) return null
            if (previous == '\r'.code && current == '\n'.code) {
                val bytes = output.toByteArray()
                return bytes.copyOf(bytes.size - 1).toString(Charsets.UTF_8)
            }
            output.write(current)
            previous = current
        }
        return null
    }

    fun writeResponse(
        socket: Socket,
        status: Int,
        body: String,
        contentType: String? = A2A_JSON_CONTENT_TYPE,
        origin: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            else -> "Error"
        }
        val output = socket.getOutputStream()
        val headers = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n")
            contentType?.let { append("Content-Type: $it\r\n") }
            append("A2A-Version: $A2A_PROTOCOL_VERSION\r\n")
            extraHeaders.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    private companion object {
        private const val MAX_LINE_BYTES = 8 * 1024
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_BODY_BYTES = 1024 * 1024
        val SINGLE_VALUE_HEADERS = setOf("authorization", "host", "origin", "content-length")
    }
}
