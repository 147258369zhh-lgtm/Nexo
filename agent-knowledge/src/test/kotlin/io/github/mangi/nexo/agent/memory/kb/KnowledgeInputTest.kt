package io.github.mangi.nexo.agent.memory.kb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class KnowledgeInputTest {
    @Test fun partialReadsAndOverflowProbeStopAtTheLimit() {
        val source = object : StringReader("abcdef") {
            override fun read(buffer: CharArray, offset: Int, length: Int) =
                super.read(buffer, offset, minOf(length, 2))
        }
        assertEquals("abcde", source.readPrefix(5))
        assertEquals("f", source.readPrefix(1))
        val stream = ByteArrayInputStream(ByteArray(256))
        val temp = File.createTempFile("kb_", ".txt")
        try {
            assertTrue(runBlocking { stageDocument(temp, 65) { stream } })
            assertEquals(65L, temp.length())
            assertEquals(191, stream.available())
        } finally {
            temp.delete()
        }
    }

    @Test fun failedOrCancelledStagingLeavesNoPartialFile() {
        for (error in listOf(IOException("read"), CancellationException("cancel"))) {
            val temp = File.createTempFile("kb_", ".txt")
            val input = object : InputStream() {
                private var remaining = 4
                override fun read(): Int = if (remaining-- > 0) 1 else throw error
            }
            if (error is CancellationException) {
                assertThrows(CancellationException::class.java) {
                    runBlocking { stageDocument(temp, 128) { input } }
                }
            } else {
                assertFalse(runBlocking { stageDocument(temp, 128) { input } })
            }
            assertFalse(temp.exists())
        }
    }

    @Test fun conversionDrainsBothPipesAndRetainsOnlyBoundedStdout() {
        val child = ConversionProcess("a".repeat(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS + 4096))
        val text = requireNotNull(collectConversion(child, 5_000))
        assertEquals(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS, text.length)
        assertTrue(text.all { it == 'a' })
        assertEquals(0, child.stdout.available())
        assertEquals(0, child.stderr.available())
    }

    @Test(timeout = 5000) fun hungPipeCannotDelayProcessTimeout() {
        val gate = CountDownLatch(1)
        val child = object : ConversionProcess("") {
            override fun getInputStream() = object : InputStream() {
                override fun read(): Int {
                    gate.await(10, TimeUnit.SECONDS)
                    return -1
                }
            }
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = false
        }
        try {
            assertNull(collectConversion(child, 50))
        } finally {
            gate.countDown()
        }
    }

    @Test fun nestedHtmlUsesABoundedTraversalAndDropsScripts() {
        val html = "<article>" + "<div>".repeat(1500) + "<p>Test article with enough text to preserve in Markdown</p>" +
            "<script>private</script>" + "</div>".repeat(1500) + "</article>"
        val (_, md) = KnowledgeDocumentConverter.htmlToCleanMarkdown(html)
        assertTrue(md.contains("Test article"))
        assertFalse(md.contains("private"))
    }

    private open class ConversionProcess(data: String) : Process() {
        val stdout = ByteArrayInputStream(data.toByteArray())
        val stderr = ByteArrayInputStream("not document text".toByteArray())
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = stderr
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor() = 0
        override fun waitFor(timeout: Long, unit: TimeUnit) = true
        override fun exitValue() = 0
        override fun destroy() = Unit
    }
}
