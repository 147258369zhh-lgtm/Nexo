package io.github.mangi.nexo.agent.device.wirelessadb

import java.io.IOException
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellV2DecoderTest {
    @Test
    fun decodesSeparateStdoutStderrAndExitFrames() {
        val decoder = ShellV2Decoder(maxOutputBytes = 32, maxFrameBytes = 128)

        decoder.accept(frame(STDOUT, "ready".toByteArray(StandardCharsets.UTF_8)))
        decoder.accept(frame(STDERR, "warning".toByteArray(StandardCharsets.UTF_8)))
        decoder.accept(frame(EXIT, byteArrayOf(7)))

        val result = decoder.finish()
        assertEquals(7, result.exitCode)
        assertEquals("ready", result.outputText())
        assertEquals("warning", result.stderr.toString(StandardCharsets.UTF_8))
    }

    @Test
    fun handlesHeadersAndBodiesSplitAcrossAdbWrites() {
        val decoder = ShellV2Decoder(maxOutputBytes = 32, maxFrameBytes = 128)
        val output = frame(STDOUT, "screen".toByteArray(StandardCharsets.UTF_8))
        val exit = frame(EXIT, byteArrayOf(0))

        decoder.accept(output.copyOfRange(0, 2))
        decoder.accept(output.copyOfRange(2, 7))
        decoder.accept(output.copyOfRange(7, output.size) + exit.copyOfRange(0, 3))
        decoder.accept(exit.copyOfRange(3, exit.size))

        val result = decoder.finish()
        assertEquals(0, result.exitCode)
        assertEquals("screen", result.outputText())
    }

    @Test
    fun limitsOutputPerStreamWhileConsumingCompleteFrames() {
        val decoder = ShellV2Decoder(maxOutputBytes = 4, maxFrameBytes = 128)
        decoder.accept(frame(STDOUT, "output".toByteArray(StandardCharsets.UTF_8)))
        decoder.accept(frame(STDERR, "error".toByteArray(StandardCharsets.UTF_8)))
        decoder.accept(frame(EXIT, byteArrayOf(0)))

        val result = decoder.finish()
        assertArrayEquals("outp".toByteArray(StandardCharsets.UTF_8), result.stdout)
        assertArrayEquals("erro".toByteArray(StandardCharsets.UTF_8), result.stderr)
    }

    @Test(expected = IOException::class)
    fun rejectsUnknownFrameTypes() {
        ShellV2Decoder(maxOutputBytes = 32, maxFrameBytes = 128).accept(frame(9, byteArrayOf(1)))
    }

    @Test(expected = IOException::class)
    fun rejectsDataAfterExitFrame() {
        val decoder = ShellV2Decoder(maxOutputBytes = 32, maxFrameBytes = 128)
        decoder.accept(frame(EXIT, byteArrayOf(0)))
        decoder.accept(frame(STDOUT, byteArrayOf(1)))
    }

    @Test(expected = IOException::class)
    fun rejectsIncompleteFrameAtStreamClose() {
        val decoder = ShellV2Decoder(maxOutputBytes = 32, maxFrameBytes = 128)
        decoder.accept(frame(STDOUT, byteArrayOf(1, 2)).copyOfRange(0, 6))
        decoder.finish()
    }

    private fun frame(type: Int, body: ByteArray): ByteArray = ByteArray(5 + body.size).also { result ->
        result[0] = type.toByte()
        for (index in 0 until 4) result[index + 1] = (body.size ushr (8 * index)).toByte()
        System.arraycopy(body, 0, result, 5, body.size)
    }

    private companion object {
        const val STDOUT = 1
        const val STDERR = 2
        const val EXIT = 3
    }
}
