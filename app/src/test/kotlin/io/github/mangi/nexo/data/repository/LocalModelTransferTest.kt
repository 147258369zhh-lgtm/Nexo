package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalModelTransferTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val downloads get() = context.filesDir.resolve("local_models/downloads").also { it.mkdirs() }

    @Before fun prepare() {
        ShadowStatFs.registerStats(context.filesDir.absolutePath, 1024 * 1024, 512 * 1024, 512 * 1024)
    }

    private suspend fun fetch(id: String, url: String, size: Long, hash: String? = null) =
        LocalModelRepository.performDownload(context, id, "Fixture", url, size, hash, null,
            listOf("text"), listOf("text")) { _, _ -> }

    @Test fun completedArchiveStillExtractsAndInstallsItsDirectory() = runBlocking {
        val part = downloads.resolve("speech.part")
        ZipOutputStream(part.outputStream()).use { stream ->
            for (file in listOf("tokens.txt", "model.int8.onnx")) {
                stream.putNextEntry(ZipEntry("sherpa-sensevoice/$file"))
                stream.write(byteArrayOf(8, 1, 2, 3))
                stream.closeEntry()
            }
        }
        val hash = LocalModelFiles.sha256(part)
        val record = fetch("speech", "http://127.0.0.1:1/asr.zip", part.length(), hash)
        assertEquals(hash, record.archiveSha256)
        assertTrue(LocalModelRepository.artifactFile(context, record).isDirectory)
        assertEquals(listOf("audio"), record.inputModalities)
        assertFalse(part.exists())
    }

    @Test fun unverifiedStaleBytesAreNotTrustedEvenWithTheRightLength() = runBlocking {
        val bytes = "LITERTLMnew".encodeToByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val range = AtomicReference<String?>()
        val received = AtomicInteger()
        server.createContext("/a.litertlm") { exchange ->
            range.set(exchange.requestHeaders.getFirst("Range"))
            received.incrementAndGet()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/a.litertlm"
            for ((index, old) in listOf("LITERTLMold", "LITERTLMold", "LITERTLM").withIndex()) {
                if (index == 0) downloads.resolve("fixture.meta").writeText("""{"id":"fixture","url":"$url"}""")
                downloads.resolve("fixture.part").writeText(old)
                val record = fetch("fixture", url, bytes.size.toLong())
                assertNull(range.get())
                assertArrayEquals(bytes, LocalModelRepository.artifactFile(context, record).readBytes())
            }
            assertEquals(3, received.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun hashlessResumeRequiresTheOriginalLastModifiedValidator() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url = "http://127.0.0.1:${server.address.port}/a.litertlm"
        val original = "Mon, 01 Jan 2024 00:00:00 GMT"
        val responseDate = AtomicReference<String?>()
        val requestedDate = AtomicReference<String?>()
        server.createContext("/a.litertlm") { exchange ->
            requestedDate.set(exchange.requestHeaders.getFirst("If-Range"))
            exchange.responseHeaders.set("Content-Range", "bytes 8-10/11")
            responseDate.get()?.let { exchange.responseHeaders.set("Last-Modified", it) }
            exchange.sendResponseHeaders(206, 3)
            exchange.responseBody.use { it.write("new".encodeToByteArray()) }
        }
        server.start()
        try {
            for (date in listOf(null, "Tue, 02 Jan 2024 00:00:00 GMT", original)) {
                responseDate.set(date)
                requestedDate.set(null)
                val part = downloads.resolve("resume.part").apply { writeText("LITERTLM") }
                val meta = downloads.resolve("resume.meta").apply {
                    writeText("""{"id":"resume","url":"$url","lastModified":"$original"}""")
                }
                val result = runCatching { fetch("resume", url, 11) }
                assertEquals(original, requestedDate.get())
                if (date == original) {
                    val file = LocalModelRepository.artifactFile(context, result.getOrThrow())
                    assertEquals("LITERTLMnew", file.readText())
                } else {
                    assertTrue((result.exceptionOrNull() as? LocalModelException)?.retryable == true)
                    assertNull(LocalModelRepository.record("resume"))
                }
                assertFalse(part.exists())
                assertFalse(meta.exists())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun cancellingTheLastProgressCallbackDoesNotPublishAnInstalledModel() = runBlocking {
        val part = downloads.resolve("cancelled.part").apply { writeText("LITERTLMdata") }
        val hash = LocalModelFiles.sha256(part)
        val failure = runCatching {
            LocalModelRepository.performDownload(
                context, "cancelled", "cancel", "http://127.0.0.1:1/a.litertlm", part.length(),
                hash, null, listOf("text"), listOf("text"),
            ) { _, _ -> throw CancellationException("cancelled") }
        }
        assertTrue(failure.exceptionOrNull() is CancellationException)
        assertNull(LocalModelRepository.record("cancelled"))
        assertEquals(hash, LocalModelFiles.sha256(part))
    }

    @Test fun lateProgressAndCompletionCannotReplaceANewerWorkRequestForTheSameSource() = runBlocking {
        val current = UUID.randomUUID()
        val old = UUID.randomUUID()
        context.getSharedPreferences("nexo_local_models", Context.MODE_PRIVATE).edit()
            .putString("download_id", "fixture")
            .putString("download_stage", "QUEUED")
            .putString("download_owner", current.toString())
            .putLong("download_updated_at", System.currentTimeMillis())
            .commit()
        LocalModelRepository.init(context)
        LocalModelRepository.refresh()
        fun progress(owner: UUID) = LocalModelRepository.updateDownloadProgress(
            owner, context, "fixture", "Fixture", LocalModelDownloadStage.DOWNLOADING, 1, 2,
        )
        assertFalse(progress(old))
        assertTrue(progress(current))
        assertFalse(LocalModelRepository.completeDownload(context, "fixture", old, LocalModelDownloadState()))
        assertEquals(LocalModelDownloadStage.DOWNLOADING, LocalModelRepository.download.value.stage)
    }
}
