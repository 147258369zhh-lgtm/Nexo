package io.github.mangi.nexo.agent.cli

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream

/** Decode one loopback request without accepting a partial body as a complete command. */
object CliHttpRequestReader {
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 2 * 1024 * 1024

    class Request internal constructor(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    fun read(input: BufferedInputStream): Request? {
        val headerBytes = ByteArrayOutputStream()
        var matched = 0
        while (headerBytes.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            headerBytes.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> if (b == '\r'.code) 1 else 0
            }
            if (matched == 4) break
        }
        if (matched != 4) return null
        val headerLines = headerBytes.toString(Charsets.UTF_8.name()).split("\r\n")
        val requestLine = headerLines.firstOrNull()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase()
        val path = requestLine[1].substringBefore('?')
        val headers = linkedMapOf<String, String>()
        headerLines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (line.isEmpty()) return@forEach
            if (colon <= 0 || line.first().isWhitespace()) return null
            val key = line.substring(0, colon).lowercase()
            if (key.any { it.isWhitespace() }) return null
            if (key in headers && (key == "authorization" || key == "content-length" || key == "transfer-encoding")) return null
            headers[key] = line.substring(colon + 1).trim()
        }
        val transfer = headers["transfer-encoding"]
        val length = headers["content-length"]
        val bodyText = if (transfer != null) {
            if (!transfer.equals("chunked", ignoreCase = true) || length != null) return null
            val decoded = readChunkedBody(input, MAX_BODY_BYTES) ?: return null
            String(decoded, Charsets.UTF_8)
        } else {
            val contentLength = if (length == null) 0 else {
                if (length.isEmpty() || length.any { it !in '0'..'9' }) return null
                length.toIntOrNull()?.takeIf { it <= MAX_BODY_BYTES } ?: return null
            }
            val bodyBytes = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                if (n <= 0) return null
                readTotal += n
            }
            String(bodyBytes, 0, readTotal, Charsets.UTF_8)
        }
        return Request(method, path, headers, bodyText)
    }

    private fun readChunkedBody(input: BufferedInputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val sizeLine = readAsciiLine(input) ?: return null
            val sizeHex = sizeLine.substringBefore(';').trim()
            if (sizeHex.isEmpty() || sizeHex.any { it.digitToIntOrNull(16) == null }) return null
            val chunkSize = sizeHex.toIntOrNull(16) ?: return null
            if (chunkSize < 0 || chunkSize > maxBytes - out.size()) return null
            if (chunkSize == 0) {
                // Consume optional trailer headers until the terminating blank line.
                var remainingHeaders = MAX_HEADER_BYTES
                while (true) {
                    val trailer = readAsciiLine(input) ?: return null
                    remainingHeaders -= trailer.length + 2
                    if (remainingHeaders < 0) return null
                    if (trailer.isEmpty()) break
                }
                break
            }
            var remaining = chunkSize
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) return null
                out.write(buf, 0, n)
                remaining -= n
            }
            // Consume CRLF (or LF) terminating the chunk payload.
            val crOrLf = input.read()
            if (crOrLf == '\r'.code) {
                if (input.read() != '\n'.code) return null
            } else if (crOrLf != '\n'.code) {
                return null
            }
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: BufferedInputStream, maxLen: Int = 2048): String? {
        val line = ByteArrayOutputStream()
        while (line.size() < maxLen) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val raw = line.toByteArray()
                val end = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                return String(raw, 0, end, Charsets.US_ASCII)
            }
            line.write(b)
        }
        return null
    }
}
