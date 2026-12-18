package io.github.zhh_lgtm.nexo.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SpeechPcmTest {
    @Test fun waveformKeepsSignedPeaksAndLevelKeepsExistingScale() {
        val samples = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        samples.putShort(32000).putShort(Short.MIN_VALUE)
        samples.putShort(-2).putShort(Short.MAX_VALUE)
        val waveform = timeDomainWaveform(samples.array())
        assertEquals(128, waveform.size)
        assertEquals(-1f, waveform[0], 0f)
        assertEquals(32767f / 32768, waveform[1], 0f)
        assertArrayEquals(FloatArray(126), waveform.copyOfRange(2, 128), 0f)
        assertEquals(0f, speechCaptureLevel(ByteArray(128)), 0f)
        assertEquals(0.5f, speechCaptureLevel(byteArrayOf(-48, 7)), 0f)
        assertEquals(1f, speechCaptureLevel(byteArrayOf(0, -128)), 0f)
    }

    @Test fun framesKeepOrderAndWavHeaderDescribesMonoPcm() = runBlocking {
        val frames = speechFrameChannel()
        frames.send(byteArrayOf(0, -128))
        frames.send(byteArrayOf(-1, 127))
        frames.close()
        val wav = collectSpeechAudio(frames)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(40, header.getInt(4))
        assertEquals("WAVEfmt ", String(wav, 8, 8, Charsets.US_ASCII))
        assertEquals(16, header.getInt(16))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16000, header.getInt(24))
        assertEquals(32000, header.getInt(28))
        assertEquals(2, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(4, header.getInt(40))
        assertArrayEquals(byteArrayOf(0, -128, -1, 127), wav.copyOfRange(44, wav.size))
    }

    @Test fun oneMinuteIsAcceptedAndAnotherSampleIsRejected() {
        fun collect(extra: Int) = runBlocking {
            val frames = speechFrameChannel()
            repeat(300) { frames.send(ByteArray(6400)) }
            if (extra > 0) frames.send(ByteArray(extra))
            frames.close()
            collectSpeechPcm(frames)
        }
        assertEquals(1920000, collect(0).size)
        val error = assertThrows(SpeechFailure::class.java) { collect(2) }
        assertEquals(SpeechErrorCode.AUDIO, error.code)
    }

    @Test fun emptyAndCancelledCapturesDoNotBecomeValidRecordings() {
        val frames = speechFrameChannel()
        frames.close()
        val failure = assertThrows(SpeechFailure::class.java) {
            runBlocking { collectSpeechAudio(frames) }
        }
        assertEquals(SpeechErrorCode.NO_SPEECH, failure.code)
        val interrupted = speechFrameChannel()
        interrupted.trySend(byteArrayOf(1, 2))
        interrupted.cancel()
        assertThrows(CancellationException::class.java) {
            runBlocking { collectSpeechPcm(interrupted) }
        }
    }
}
