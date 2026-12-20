package io.github.mangi.nexo.core

import android.app.Application
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.workDataOf
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.data.repository.LocalModelDownloadStage
import io.github.mangi.nexo.data.repository.LocalModelDownloadWorker
import io.github.mangi.nexo.data.repository.LocalModelRepository
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.robolectric.shadows.ShadowStatFs
import androidx.work.Data
import androidx.work.DefaultWorkerFactory
import androidx.work.ForegroundUpdater
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.google.common.util.concurrent.ListenableFuture
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoWorkerFactoryTest {
    private val factory: WorkerFactory = DefaultWorkerFactory
    private val executor = Executor { it.run() }

    private fun completedVoidFuture(): ListenableFuture<Void> = object : ListenableFuture<Void> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun get(): Void? = null
        override fun get(timeout: Long, unit: TimeUnit): Void? = null
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
    }

    private fun parameters(
        input: Data = Data.EMPTY,
        attempt: Int = 0,
    ): WorkerParameters {
        val taskExecutor = WorkManagerTaskExecutor(executor)
        val progressUpdater = ProgressUpdater { _, _, _ -> completedVoidFuture() }
        val foregroundUpdater = ForegroundUpdater { _, _, _ -> completedVoidFuture() }
        val ctor = WorkerParameters::class.java.declaredConstructors.first().apply { isAccessible = true }
        val args = ctor.parameterTypes.map { type ->
            when (type) {
                UUID::class.java -> UUID.randomUUID()
                Data::class.java -> input
                Collection::class.java -> emptyList<String>()
                WorkerParameters.RuntimeExtras::class.java -> WorkerParameters.RuntimeExtras()
                Int::class.javaPrimitiveType, Int::class.java -> attempt
                Executor::class.java -> executor
                CoroutineContext::class.java -> Dispatchers.Default
                TaskExecutor::class.java -> taskExecutor
                androidx.work.WorkerFactory::class.java -> factory
                ProgressUpdater::class.java -> progressUpdater
                ForegroundUpdater::class.java -> foregroundUpdater
                else -> error("Unexpected WorkerParameters constructor param: $type")
            }
        }.toTypedArray()
        return ctor.newInstance(*args) as WorkerParameters
    }

    private fun restoredDownload(input: Data, attempt: Int = 0): LocalModelDownloadWorker {
        val app = RuntimeEnvironment.getApplication()
        val params = parameters(input, attempt)
        app.getSharedPreferences("nexo_local_models", Context.MODE_PRIVATE).edit()
            .putString("download_id", "fixture")
            .putString("download_stage", "QUEUED")
            .putString("download_owner", params.id.toString())
            .putLong("download_updated_at", System.currentTimeMillis())
            .commit()
        ShadowStatFs.registerStats(app.filesDir.absolutePath, 1024 * 1024, 512 * 1024, 512 * 1024)
        return factory.createWorkerWithDefaultFallback(
            app, "io.github.mangi.nexo.data.repository.LocalModelDownloadWorker", params,
        ) as LocalModelDownloadWorker
    }

    @Test fun restoredDownloadTriesTheMirrorAndPublishesItsSource() = runBlocking {
        val bytes = "LITERTLMfixture".encodeToByteArray()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/primary.litertlm") { exchange ->
            hits.add("primary")
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.createContext("/mirror.litertlm") { exchange ->
            hits.add("mirror")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val mirror = "$base/mirror.litertlm"
            val worker = restoredDownload(workDataOf(
                "id" to "fixture", "url" to "$base/primary.litertlm",
                "expectedSize" to bytes.size.toLong(), "fallbackUrls" to arrayOf(mirror),
            ))
            assertEquals(ListenableWorker.Result.success(workDataOf("recordId" to "fixture")), worker.doWork())
            assertEquals(listOf("primary", "mirror"), hits.toList())
            val state = LocalModelRepository.download.value
            assertEquals(LocalModelDownloadStage.COMPLETED, state.stage)
            assertEquals(mirror, state.sourceUrl)
            assertEquals(bytes.size.toLong(), state.bytesDownloaded)
        } finally {
            server.stop(0)
        }
    }

    private suspend fun retryableDownload(attempt: Int): ListenableWorker.Result {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/model.litertlm") { exchange ->
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/model.litertlm"
            return restoredDownload(workDataOf("id" to "fixture", "url" to url), attempt).doWork()
        } finally {
            server.stop(0)
        }
    }

    @Test fun transientFailureQueuesBeforeTheLastAttempt() = runBlocking {
        assertEquals(ListenableWorker.Result.retry(), retryableDownload(2))
        assertEquals(LocalModelDownloadStage.QUEUED, LocalModelRepository.download.value.stage)
    }

    @Test fun transientFailureStopsAtTheExistingRetryLimit() = runBlocking {
        assertEquals(ListenableWorker.Result.failure(), retryableDownload(3))
        assertEquals(LocalModelDownloadStage.FAILED, LocalModelRepository.download.value.stage)
    }

    @Test fun currentWorkersResolveInTheIndependentPackage() {
        val app = RuntimeEnvironment.getApplication()
        val suffixes = listOf(
            "agent.memory.MemoryMaintenanceWorker", "fork.conversations.ConversationArchiveWorker",
            "fork.tasks.AgentTaskWorker", "fork.tasks.AgentTaskDeadlineWorker",
            "data.repository.AutoBackupWorker", "data.repository.LocalModelDownloadWorker",
            "agent.capability.SkillUpdateWorker", "agent.skill.SkillEvolutionWorker",
            "agent.runtime.AgentOfficialPriceRefreshWorker",
        )
        suffixes.forEach { suffix ->
            val params = parameters()
            val worker = factory.createWorkerWithDefaultFallback(app, "io.github.mangi.nexo.$suffix", params)
            assertNotNull(suffix, worker)
            assertEquals("io.github.mangi.nexo.$suffix", worker!!.javaClass.name)
            assertEquals(params.id, worker.id)
            assertSame(app, worker.applicationContext)
        }
    }

    @Test fun unknownWorkersAreLeftToTheDefaultFactory() {
        assertNull(factory.createWorker(RuntimeEnvironment.getApplication(), "external.UnknownWorker", parameters()))
    }
}
