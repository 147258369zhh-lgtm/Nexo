package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ModelDownloadResumeTest {
    @Test fun rescheduledWorkKeepsItsDownloadOwner() {
        val context = RuntimeEnvironment.getApplication() as Context
        val owner = UUID.randomUUID()
        val status = LocalModelDownloadStatus()
        val downloading = LocalModelDownloadState(id = "fixture", stage = LocalModelDownloadStage.DOWNLOADING)
        status.begin(context, downloading, owner)
        assertTrue(status.update(context, "fixture", owner, downloading.copy(stage = LocalModelDownloadStage.QUEUED)))
        val restored = LocalModelDownloadStatus()
        restored.restore(context)
        assertFalse(restored.update(context, "fixture", UUID.randomUUID(), downloading))
        assertTrue(restored.update(context, "fixture", owner, downloading))
        assertEquals(LocalModelDownloadStage.DOWNLOADING, restored.state.value.stage)
        val work = object : LocalModelWork {
            override fun active(context: Context) = true
            override fun enqueue(context: Context, request: LocalModelDownloadState, preset: LocalModelPreset?, workId: UUID) = Unit
            override fun cancel(context: Context, workId: UUID?) = Unit
        }
        restored.cancel(context, work)
        restored.clear(context)
    }

    @Test fun cancellationCannotBeOverwrittenByStoppedWorker() {
        val context = RuntimeEnvironment.getApplication() as Context
        val owner = UUID.randomUUID()
        var cancelledOwner: UUID? = null
        val work = object : LocalModelWork {
            override fun active(context: Context) = true
            override fun enqueue(context: Context, request: LocalModelDownloadState, preset: LocalModelPreset?, workId: UUID) = Unit
            override fun cancel(context: Context, workId: UUID?) { cancelledOwner = workId }
        }
        val status = LocalModelDownloadStatus()
        status.begin(context, LocalModelDownloadState(id = "fixture", stage = LocalModelDownloadStage.DOWNLOADING), owner)
        status.cancel(context, work)
        assertEquals(owner, cancelledOwner)
        assertFalse(status.update(context, "fixture", owner, LocalModelDownloadState(id = "fixture", stage = LocalModelDownloadStage.QUEUED)))
        assertEquals(LocalModelDownloadStage.CANCELLED, status.state.value.stage)
        status.clear(context)
    }

    @Test fun stoppedTransferKeepsPartialAndResumesWithIfRange() = runBlocking {
        val context = RuntimeEnvironment.getApplication() as Context
        val work = object : LocalModelWork {
            override fun active(context: Context) = false
            override fun enqueue(context: Context, request: LocalModelDownloadState, preset: LocalModelPreset?, workId: UUID) = Unit
            override fun cancel(context: Context, workId: UUID?) = Unit
        }
        val store = object : LocalModelStore(
            java.lang.reflect.Proxy.newProxyInstance(LocalModelProviders::class.java.classLoader, arrayOf(LocalModelProviders::class.java)) { _, _, _ -> error("unused") } as LocalModelProviders,
            java.lang.reflect.Proxy.newProxyInstance(LocalModelArchives::class.java.classLoader, arrayOf(LocalModelArchives::class.java)) { _, _, _ -> error("unused") } as LocalModelArchives,
            work,
        ) {}
        val bytes = ByteArray(5 * 1024 * 1024) { (it % 251).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        var range: String? = null
        var ifRange: String? = null
        server.createContext("/model.gguf") { exchange ->
            val requested = exchange.requestHeaders.getFirst("Range")
            if (requested != null) {
                range = requested
                ifRange = exchange.requestHeaders.getFirst("If-Range")
            }
            val offset = requested?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            exchange.responseHeaders.add("ETag", "\"fixture-v1\"")
            if (offset > 0) exchange.responseHeaders.add("Content-Range", "bytes $offset-${bytes.lastIndex}/${bytes.size}")
            exchange.sendResponseHeaders(if (offset > 0) 206 else 200, (bytes.size - offset).toLong())
            try { exchange.responseBody.use { it.write(bytes, offset, bytes.size - offset) } } catch (_: java.io.IOException) { exchange.close() }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/model.gguf"
            val id = "resume-${UUID.randomUUID()}"
            val part = downloadDirectory(context).resolve("$id.part")
            val meta = partMetaFile(context, id)
            try {
                try {
                    store.fetchModel(url, part, meta, id, 0, null, bytes.size.toLong(), false) { _, _ ->
                        throw CancellationException("system timeout")
                    }
                    fail("download should have stopped")
                } catch (_: CancellationException) { }
                val offset = part.length()
                assertTrue(offset in 1 until bytes.size.toLong())
                assertTrue(meta.isFile)
                val savedMeta = store.json.decodeFromString<LocalModelPartMeta>(meta.readText())
                assertEquals(id, savedMeta.id)
                assertEquals(url, savedMeta.url)
                store.fetchModel(url, part, meta, id, offset, savedMeta, bytes.size.toLong(), false) { _, _ -> }
                assertEquals("bytes=$offset-", range)
                assertEquals("\"fixture-v1\"", ifRange)
                assertArrayEquals(bytes, part.readBytes())
            } finally {
                part.delete()
                meta.delete()
            }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
