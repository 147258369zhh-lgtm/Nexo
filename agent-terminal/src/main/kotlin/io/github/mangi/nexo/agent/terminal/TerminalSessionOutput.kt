package io.github.mangi.nexo.agent.terminal

import java.io.IOException
import java.io.InputStream

/** Keep a bounded response prefix and a separate tail for the shell's final status record. */
internal class TerminalSessionOutput {
    var onChange: () -> Unit = {}
    private val prefix = StringBuilder()
    private val tail = StringBuilder()
    private var expected = ""
    private var completion: SessionStatusProtocol.Status? = null
    private var received = 0L

    private var archive: TerminalLogCapture.Stream? = null

    @Synchronized fun begin(marker: String, capture: TerminalLogCapture.Stream? = null) {
        clear()
        expected = marker
        archive = capture
    }

    fun readFrom(stream: InputStream) {
        val reader = stream.reader(Charsets.UTF_8)
        val chunk = CharArray(DEFAULT_BUFFER_SIZE)
        try {
            while (true) {
                val count = reader.read(chunk)
                if (count < 0) return
                accept(chunk, count)
            }
        } catch (failure: IOException) {
            // Closing the shell closes both pipes while the reader is blocked.
            if (failure is java.io.InterruptedIOException) Thread.currentThread().interrupt()
        } finally {
            onChange()
        }
    }

    // Detect the delimiter before discarding any tail bytes. Even a busy background job
    // cannot push a completed record out between polls, or append to a completed reply.
    @Synchronized private fun accept(chunk: CharArray, count: Int) {
        onChange()
        if (completion != null || expected.isEmpty()) return
        received += count
        prefix.append(chunk, 0, minOf(count, PREFIX_CHARS - prefix.length))
        tail.append(chunk, 0, count)
        val start = tail.indexOf("\n$expected:")
        val end = if (start >= 0) tail.indexOf("\n", start + 1) else -1
        if (end >= 0) {
            val line = tail.substring(start + 1, end).trimEnd('\r')
            completion = SessionStatusProtocol.parseStatusLine(line, expected)
            received -= tail.length - start
            prefix.setLength(minOf(received, prefix.length.toLong()).toInt())
            archive?.accept(tail.substring(0, start).toByteArray())
            tail.setLength(0)
        } else if (tail.length > TAIL_CHARS) {
            var split = tail.length - TAIL_CHARS
            if (tail[split - 1].isHighSurrogate()) split--
            archive?.accept(tail.substring(0, split).toByteArray())
            tail.delete(0, split)
        }
    }

    @Synchronized fun text(): String = prefix.toString()

    @Synchronized fun truncated(): Boolean = received > prefix.length

    @Synchronized fun status(marker: String): SessionStatusProtocol.Status? =
        completion.takeIf { marker == expected }

    @Synchronized fun clear() {
        if (tail.isNotEmpty()) archive?.accept(tail.toString().toByteArray())
        archive = null
        expected = ""
        completion = null
        received = 0
        prefix.setLength(0)
        tail.setLength(0)
    }

    private companion object {
        const val PREFIX_CHARS = 64 * 1024
        const val TAIL_CHARS = 16 * 1024
    }
}
