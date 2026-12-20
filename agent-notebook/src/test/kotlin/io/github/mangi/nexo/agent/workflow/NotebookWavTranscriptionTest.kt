package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NotebookWavTranscriptionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun shortRecordingPreservesOriginalWavForFileRecognition() = runBlocking {
        val file = temp.newFile()
        val samples = byteArrayOf(1, 2)
        val wav = pcmToWav(samples)
        file.writeBytes(wav)
        val result = transcribeNotebookWav(file) { pcm, container ->
            assertArrayEquals(samples, pcm)
            assertArrayEquals(wav, container)
            "short"
        }
        assertEquals("short", result)
    }

    @Test fun longRecordingIncludesFinalPartialMinuteWithItsOwnWavHeader() = runBlocking {
        val file = temp.newFile()
        val first = ByteArray(SpeechCaptureFormat.MAX_BYTES) { it.toByte() }
        val tail = byteArrayOf(11, 12)
        file.writeBytes(pcmToWav(first + tail))
        var calls = 0
        val result = transcribeNotebookWav(file) { pcm, wav ->
            val expected = if (calls++ == 0) first else tail
            assertArrayEquals(expected, pcm)
            assertArrayEquals(pcmToWav(expected), wav)
            "part $calls"
        }
        assertEquals(2, calls)
        assertEquals("part 1\npart 2", result)
    }

    @Test fun incompleteLongRecordingFailsBeforeSendingAnyAudio() {
        val file = temp.newFile()
        val stale = pcmToWav(ByteArray(SpeechCaptureFormat.MAX_BYTES)) + byteArrayOf(1, 2)
        file.writeBytes(stale)
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { transcribeNotebookWav(file) { _, _ -> error("Unexpected recognition") } }
        }
        assertEquals("录音文件不完整，原录音已保留", error.message)
        assertArrayEquals(stale, file.readBytes())
    }

    @Test fun longTranscriptLimitIncludesSeparatorAndLeavesRecordingIntact() {
        val file = temp.newFile()
        val wav = pcmToWav(ByteArray(SpeechCaptureFormat.MAX_BYTES + 2))
        file.writeBytes(wav)
        val error = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { transcribeNotebookWav(file) { _, _ -> "a".repeat(128_000) } }
        }
        assertEquals("转写文字超过单篇笔记上限，原录音已保留", error.message)
        assertArrayEquals(wav, file.readBytes())
    }
}
