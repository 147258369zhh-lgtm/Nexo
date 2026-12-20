package io.github.mangi.nexo.agent.voice

/** Scores the most recent eight seconds of 16 kHz mono speech. */
internal fun interface SmartTurnScorer {
    fun isComplete(samples: FloatArray): Boolean
}

internal class SpeechEndpointDetector(
    private var probability: ((FloatArray) -> Float)? = null,
    private var smartTurn: SmartTurnScorer? = null,
    limitMs: Int = 2_000,
    private val release: () -> Unit = {},
) : AutoCloseable {
    private val fallback = AdaptiveEnergyEndpoint(silenceMillis = limitMs.coerceAtLeast(1))
    private val window = FloatArray(512)
    private var filled = 0
    private var speech = false
    private var voiced = 0
    private var silence = 0
    private var scored = false
    private var closed = false
    private val maxSilence = limitMs.coerceAtLeast(1) * 16
    private val history = if (smartTurn != null) FloatArray(8 * 16_000) else null
    private var cursor = 0
    private var length = 0

    fun accept(samples: FloatArray): Boolean {
        check(!closed)
        // Keep the fallback clock current even when native inference fails mid-utterance.
        val energyEnd = fallback.accept(samples)
        if (probability == null) return energyEnd
        var offset = 0
        while (offset < samples.size) {
            val count = minOf(window.size - filled, samples.size - offset)
            samples.copyInto(window, filled, offset, offset + count)
            filled += count
            offset += count
            if (filled != window.size) continue
            filled = 0
            val score = endpointAttempt { probability!!(window).also { check(it in 0f..1f) } }
            if (score == null) {
                probability = null
                if (energyEnd) return true
                if (speech) fallback.resumeSpeech(voiced, silence)
                return false
            }
            if (observe(score)) {
                speech = false
                voiced = 0
                silence = 0
                scored = false
                length = 0
                fallback.reset()
                return true
            }
        }
        return false
    }

    private fun observe(score: Float): Boolean {
        if (score >= (if (speech) 0.35f else 0.5f)) {
            voiced += window.size
            if (voiced >= 160 * 16) speech = true
            silence = 0
            scored = false
        } else if (!speech) {
            voiced = 0
        } else {
            silence += window.size
        }
        history?.let {
            window.copyInto(it, cursor)
            cursor = (cursor + window.size) % it.size
            length = minOf(length + window.size, it.size)
        }
        if (!speech) return false
        val adaptiveSilence = fallback.adaptiveSilenceMillis(voiced.toLong()) * 16
        if (silence < minOf(320 * 16, adaptiveSilence)) return false
        val scorer = smartTurn ?: return silence >= adaptiveSilence
        if (!scored) {
            scored = true
            val data = checkNotNull(history)
            val start = (cursor + data.size - length) % data.size
            val audio = FloatArray(length - silence) { data[(start + it) % data.size] }
            val complete = endpointAttempt { scorer.isComplete(audio) }
            if (complete == true) return true
            if (complete == null) smartTurn = null
        }
        return silence >= maxSilence
    }

    override fun close() {
        if (closed) return
        closed = true
        history?.fill(0f)
        window.fill(0f)
        release()
    }
}
