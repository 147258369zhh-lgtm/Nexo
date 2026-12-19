package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.voice.pcmToWav
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSynthesisToolTest {
    @Test
    fun outputNameCannotEscapeTheAudioDirectory() {
        assertEquals("safe.wav", VoiceSynthesisExecution.outputFileName("../safe.wav", "正文"))
        assertEquals("safe.wav", VoiceSynthesisExecution.outputFileName("C:\\temp\\safe.wav", "正文"))
        assertEquals("a-b.wav", VoiceSynthesisExecution.outputFileName("a:b", "正文"))
    }

    @Test
    fun synthesizedWavUsesThePlaybackSampleRate() {
        val wav = pcmToWav(byteArrayOf(0, 0, 1, 0), sampleRate = 24_000)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(24_000, header.getInt(24))
        assertEquals(48_000, header.getInt(28))
        assertTrue(String(wav, 0, 4, Charsets.US_ASCII) == "RIFF")
        assertTrue(String(wav, 8, 4, Charsets.US_ASCII) == "WAVE")
    }

    @Test
    fun generatedNamesCannotInjectPathsThroughSpeechText() {
        val name = VoiceSynthesisExecution.outputFileName("", "../a/b\\c:?.")
        assertTrue(name.none { it in "/\\:?" })
        assertTrue(name.endsWith(".wav"))
    }

    @Test
    fun publishingTheSameNameConcurrentlyKeepsBothCompleteWavFiles() {
        val root = org.junit.rules.TemporaryFolder().apply { create() }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val tasks = listOf(1, 2).map { value ->
                pool.submit<java.io.File> {
                    val bytes = java.io.ByteArrayOutputStream().apply { write(byteArrayOf(value.toByte(), 0)) }
                    VoiceSynthesisExecution.publishAudio(root.root, "a.wav", bytes) {}
                }
            }
            val files = tasks.map { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(setOf("a.wav", "a-2.wav"), files.map { it.name }.toSet())
            files.forEachIndexed { index, file ->
                org.junit.Assert.assertArrayEquals(
                    pcmToWav(byteArrayOf((index + 1).toByte(), 0), 24_000), file.readBytes(),
                )
            }
            val audio = java.io.File(root.root, "audio")
            org.junit.Assert.assertThrows(java.util.concurrent.CancellationException::class.java) {
                VoiceSynthesisExecution.publishAudio(root.root, "cancel.wav", java.io.ByteArrayOutputStream()) {
                    throw java.util.concurrent.CancellationException()
                }
            }
            assertEquals(files.toSet(), audio.canonicalFile.listFiles()!!.toSet())
        } finally {
            pool.shutdownNow()
            root.delete()
        }
    }
}
