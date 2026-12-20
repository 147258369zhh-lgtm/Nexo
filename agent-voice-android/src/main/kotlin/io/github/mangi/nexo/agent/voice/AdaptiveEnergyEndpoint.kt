package io.github.mangi.nexo.agent.voice

import kotlin.math.sqrt

/** Processes 16 kHz mono PCM frames and reports an endpoint after speech followed by silence. */
internal class AdaptiveEnergyEndpoint(
    private val sampleRate: Int = 16_000,
    private val silenceMillis: Int = 2_000,
    private val minimumSpeechMillis: Int = 200,
) {
    init {
        require(sampleRate > 0 && silenceMillis > 0 && minimumSpeechMillis > 0)
    }

    private var noiseRms = 0.003
    private var speechSamples = 0L
    private var silenceSamples = 0L
    private var hasSpeech = false

    fun accept(samples: FloatArray): Boolean {
        if (samples.isEmpty()) return false
        val energy = samples.fold(0.0) { sum, sample -> sum + sample * sample }
        val rms = sqrt(energy / samples.size)
        val speech = rms > maxOf(0.008, noiseRms * 3.0)
        if (speech) {
            speechSamples += samples.size
            silenceSamples = 0
            if (speechSamples * 1000 >= minimumSpeechMillis.toLong() * sampleRate) hasSpeech = true
        } else {
            noiseRms = noiseRms * 0.95 + rms * 0.05
            if (hasSpeech) silenceSamples += samples.size else speechSamples = 0
        }
        if (hasSpeech && silenceSamples * 1000 >= adaptiveSilenceMillis(speechSamples).toLong() * sampleRate) {
            reset()
            return true
        }
        return false
    }

    fun adaptiveSilenceMillis(voicedSamples: Long): Int {
        val speechMillis = voicedSamples * 1000 / sampleRate
        val speechAllowance = (speechMillis / 10).coerceIn(0, 350).toInt()
        val noiseAllowance = (noiseRms * 10_000).toInt().coerceIn(0, 150)
        return minOf(silenceMillis, 350 + speechAllowance + noiseAllowance)
    }

    fun resumeSpeech(voiced: Int, silence: Int) {
        hasSpeech = true
        speechSamples = maxOf(speechSamples, voiced.toLong())
        silenceSamples = maxOf(silenceSamples, silence.toLong())
    }

    fun reset() {
        speechSamples = 0
        silenceSamples = 0
        hasSpeech = false
    }
}
