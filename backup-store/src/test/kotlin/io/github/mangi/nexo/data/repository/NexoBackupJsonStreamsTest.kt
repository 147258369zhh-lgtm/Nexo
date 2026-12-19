package io.github.mangi.nexo.data.repository

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class NexoBackupJsonStreamsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Serializable
    private data class Header(val format: String)

    private suspend fun stage(input: InputStream) =
        NexoBackupJsonStreams.stage(context, input, Header.serializer(), { header, _ -> header })

    @Test fun missingStagedRecordsMustNotEraseExistingData() {
        runBlocking {
            stage("""{"format":"nexo-backup"}""".byteInputStream()).use { staged ->
                staged.messages { error("legacy array should be absent") }
            }
            stage("""{"format":"nexo-backup","messages":[]}""".byteInputStream()).use { staged ->
                staged.messages { error("no messages") }
                val dir = context.cacheDir.listFiles().orEmpty().single { it.name.startsWith("nexo_backup_") }
                assertTrue(File(dir, "messages.json").delete())
                assertThrows(NexoBackupException::class.java) { runBlocking { staged.messages {} } }
            }
        }
        assertCleanStaging()
    }

    @Test fun duplicateRecordKeysAndInvalidUtf8AreRejectedBeforeRestore() {
        val duplicate = """{"format":"nexo-backup","messages":[{"id":"one","id":"two"}]}""".encodeToByteArray()
        val malformed = """{"format":"x"}""".encodeToByteArray().apply { this[size - 3] = 0xff.toByte() }
        for (bytes in listOf(duplicate, malformed)) {
            assertThrows(NexoBackupException::class.java) { runBlocking { stage(bytes.inputStream()).close() } }
            assertCleanStaging()
        }
    }

    @Test
    fun cancellingStagingClosesTemporaryFilesAndPreservesTheCallerStream() = runBlocking {
        val job = Job()
        var closed = false
        val input = object : ByteArrayInputStream("""{"exportedAt":0,"messages":[],"memoryMd":"内容"}""".toByteArray()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, minOf(length, 8))
                job.cancel()
                return count
            }
            override fun close() { closed = true; super.close() }
        }
        var cancelled = false
        try { withContext(job) { stage(input).close() } }
        catch (_: CancellationException) { cancelled = true }

        assertTrue(cancelled)
        assertFalse(closed)
        assertCleanStaging()
    }

    @Test
    fun byteLimitStopsBothSingleByteAndBufferedReads() {
        for (buffered in listOf(false, true)) {
            val input = NexoBackupJsonStreams.LimitedInput(ByteArrayInputStream(ByteArray(65)), 64)
            var rejected = false
            try {
                if (buffered) input.readBytes() else while (input.read() >= 0) { }
            } catch (_: NexoBackupException) { rejected = true }
            assertTrue(rejected)
        }
    }

    @Test
    fun exportLimitsAndCancellationKeepTheDestinationUntouched() = runBlocking {
        val output = ByteArrayOutputStream()
        var rejected = false
        try {
            NexoBackupJsonStreams.export(context, output, maxBytes = 64) { writer ->
                writer.value("memoryMd", String.serializer(), "x".repeat(128))
                NexoBackupSummary(0, 0, 0, 0, 128)
            }
        } catch (_: NexoBackupException) { rejected = true }
        assertTrue(rejected)
        assertEquals(0, output.size())
        assertCleanStaging()

        val job = Job()
        var cancelled = false
        try {
            withContext(job) {
                NexoBackupJsonStreams.export(context, output) { writer ->
                    writer.value("memoryMd", String.serializer(), "内容")
                    job.cancel()
                    NexoBackupSummary(0, 0, 0, 0, 6)
                }
            }
        } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(0, output.size())
        assertCleanStaging()
    }

    private fun assertCleanStaging() {
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("nexo_backup_") })
    }
}
