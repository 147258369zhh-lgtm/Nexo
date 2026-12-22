package io.github.mangi.nexo.agent.model

import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SseContentSnifferTest {
    @Test fun detectsSplitSseAndReplaysEveryByte() {
        val bytes = " \r\ndata: {\"x\":1}\n\n".toByteArray()
        val input = object : InputStream() {
            var index = 0
            override fun read(): Int = if (index < bytes.size) bytes[index++].toInt() and 255 else -1
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val value = read()
                if (value < 0) return -1
                buffer[offset] = value.toByte()
                return 1
            }
        }
        val (sse, replay) = sniffSse(input) {}
        assertTrue(sse)
        assertEquals(String(bytes), replay.readBytes().toString(Charsets.UTF_8))
    }

    @Test fun preservesJsonAndShortPrefixes() {
        for (value in listOf("  {\"data\":1}", "dat", "", "[1]")) {
            val (sse, replay) = sniffSse(value.byteInputStream()) {}
            assertFalse(sse)
            assertEquals(value, replay.readBytes().toString(Charsets.UTF_8))
        }
    }
}
