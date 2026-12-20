package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import org.junit.Assert.*
import org.junit.Test

class NotepadAudioTest {
    @Test fun recorderWavRoundTripsAndFramesPreserveAudio() {
        val pcm = ByteArray(SpeechCaptureFormat.FRAME_BYTES * 2 + 8) { it.toByte() }
        val decoded = notepadWavPcm(pcmToWav(pcm))
        val frames = notepadPcmFrames(decoded)
        assertEquals(listOf(SpeechCaptureFormat.FRAME_BYTES, SpeechCaptureFormat.FRAME_BYTES, 8), frames.map { it.size })
        assertArrayEquals(pcm, frames.fold(ByteArray(0)) { all, frame -> all + frame })
    }

    @Test fun rejectsWrongFormatAndTruncatedAudio() {
        val wav = pcmToWav(ByteArray(100), sampleRate = 8000)
        assertThrows(IllegalArgumentException::class.java) { notepadWavPcm(wav) }
        val valid = pcmToWav(ByteArray(100))
        assertThrows(IllegalArgumentException::class.java) { notepadWavPcm(valid.copyOf(valid.size - 1)) }
    }
}
