package io.github.mangi.nexo.agent.model

import java.io.BufferedInputStream
import java.io.InputStream

/** Detect an SSE field without waiting for the response body to finish. */
internal fun sniffSse(input: InputStream, checkActive: () -> Unit): Pair<Boolean, BufferedInputStream> {
    val stream = BufferedInputStream(input)
    stream.mark(4096)
    val prefixes = listOf("data:", "event:", "id:", "retry:", ":")
    val prefix = StringBuilder()
    var matches = prefixes
    var sse = false
    var bytesRead = 0
    while (bytesRead < 4096) {
        checkActive()
        val byte = stream.read()
        if (byte == -1) break
        bytesRead++
        if (prefix.isEmpty() && (byte == 32 || byte == 9 || byte == 10 || byte == 13)) continue
        prefix.append(byte.toChar())
        matches = matches.filter { it.startsWith(prefix.toString()) }
        if (matches.isEmpty()) break
        if (matches.any { it.length == prefix.length }) {
            sse = true
            break
        }
    }
    stream.reset()
    return sse to stream
}
