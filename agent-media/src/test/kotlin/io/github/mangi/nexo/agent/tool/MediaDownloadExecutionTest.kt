package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import java.io.ByteArrayInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaDownloadExecutionTest {
    @get:Rule val temp = TemporaryFolder()
    private val controller = SimpleModelCallControl()

    private fun save(body: ByteArray, length: Long = -1, limit: Long = 16_384, hash: String? = null) =
        MediaDownloadExecution.saveBody(
            object : ByteArrayInputStream(body) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int = super.read(bytes, off, minOf(len, 3))
            }, temp.newFile(), length, limit, Long.MAX_VALUE, hash, controller,
        )

    @Test
    fun fragmentedUnlabelledDownloadRetainsABoundedHeaderAndRealMime() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 13, 10, 26, 10) + ByteArray(8_192)
        val saved = save(png)
        assertArrayEquals(png.copyOf(4096), saved.header)
        assertEquals(png.size.toLong(), saved.size)
        assertEquals("image/png", NexoArtifactMedia.detectedMimeType("application/octet-stream", "download", null, saved.header))
    }

    @Test
    fun unknownLengthStillChecksSizeAndIntegrity() {
        val body = ByteArray(7)
        assertThrows(IllegalStateException::class.java) { save(body, limit = 6) }
        assertThrows(IllegalStateException::class.java) { save(body, length = 9) }
        assertThrows(IllegalStateException::class.java) { save(body, hash = "bad") }
        assertThrows(IllegalStateException::class.java) { save(ByteArray(0)) }
    }

    @Test
    fun writeFailureReportsStorageError() {
        val partial = temp.newFile()
        val failure = assertThrows(IOException::class.java) {
            MediaDownloadExecution.saveBody(
                ByteArrayInputStream(ByteArray(10)), partial, -1, 100, Long.MAX_VALUE, null, controller,
                openOutput = { file ->
                    object : FileOutputStream(file) {
                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            throw IOException("disk full")
                        }
                    }
                },
            )
        }
        assertEquals("disk full", failure.cause?.message)
        assertEquals("保存下载文件失败，请检查存储空间和目录权限", failure.message)
    }

    @Test
    fun cancelledRunDoesNotConsumeTheBody() {
        controller.cancel()
        assertThrows(CancellationException::class.java) { save(ByteArray(5)) }
    }

}
