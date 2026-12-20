package io.github.mangi.nexo.agent.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveEnergyEndpointTest {
    private val frameSize = 320

    @Test
    fun endsOnlyAfterSpeechAndTrailingSilence() {
        val endpoint = AdaptiveEnergyEndpoint()
        repeat(40) { assertFalse(endpoint.accept(FloatArray(frameSize))) }
        repeat(10) { assertFalse(endpoint.accept(FloatArray(frameSize) { 0.1f })) }
        repeat(18) { assertFalse(endpoint.accept(FloatArray(frameSize))) }
        assertTrue(endpoint.accept(FloatArray(frameSize)))
        assertFalse(endpoint.accept(FloatArray(frameSize)))
    }


    @Test
    fun configuredLimitCapsAdaptiveSilenceAndLongSpeechWaitsLonger() {
        fun duration(limit: Int, speechFrames: Int, noise: Float = 0f): Int {
            val endpoint = AdaptiveEnergyEndpoint(silenceMillis = limit)
            repeat(40) { endpoint.accept(FloatArray(frameSize) { noise }) }
            repeat(speechFrames) { endpoint.accept(FloatArray(frameSize) { 0.1f }) }
            return (1..100).first { endpoint.accept(FloatArray(frameSize) { noise }) } * 20
        }
        org.junit.Assert.assertEquals(200, duration(200, 100))
        assertTrue(duration(2_000, 100) > duration(2_000, 10))
        assertTrue(duration(2_000, 100) < 2_000)
        assertTrue(duration(2_000, 100, 0.006f) > duration(2_000, 100))
    }

    @Test
    fun ignoresShortNoiseAndResetClearsSpeech() {
        val endpoint = AdaptiveEnergyEndpoint()
        repeat(5) { assertFalse(endpoint.accept(FloatArray(frameSize) { 0.1f })) }
        repeat(40) { assertFalse(endpoint.accept(FloatArray(frameSize))) }
        repeat(10) { endpoint.accept(FloatArray(frameSize) { 0.1f }) }
        endpoint.reset()
        repeat(40) { assertFalse(endpoint.accept(FloatArray(frameSize))) }
    }
}
