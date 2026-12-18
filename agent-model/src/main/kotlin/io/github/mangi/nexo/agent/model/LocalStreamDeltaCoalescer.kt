package io.github.mangi.nexo.agent.model

import android.os.SystemClock

/**
 * Coalesces high-frequency native token deltas (40-100+ tok/s) into UI-friendly batches
 * so Compose and Markdown parsers do not recompose the main thread on every single token.
 */
class LocalStreamDeltaCoalescer(
    private val minFlushIntervalMs: Long = 45L,
    private val maxBufferedChars: Int = 24,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val emit: (String) -> Unit,
) {
    private val buffer = StringBuilder()
    private var lastEmitAtMs: Long = 0L

    fun accept(chunk: String) {
        if (chunk.isEmpty()) return
        buffer.append(chunk)
        val now = nowMs()
        val elapsed = now - lastEmitAtMs
        if (lastEmitAtMs == 0L ||
            elapsed >= minFlushIntervalMs ||
            buffer.length >= maxBufferedChars ||
            '\n' in chunk
        ) {
            flush(now)
        }
    }

    fun flush(timestampMs: Long = nowMs()) {
        if (buffer.isEmpty()) return
        val text = buffer.toString()
        buffer.setLength(0)
        lastEmitAtMs = timestampMs
        emit(text)
    }
}
