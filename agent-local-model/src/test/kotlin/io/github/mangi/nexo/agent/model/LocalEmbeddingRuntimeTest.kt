package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import android.app.ActivityManager
import android.app.Application
import android.os.DeadObjectException
import com.google.ai.edge.litertlm.Backend
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalEmbeddingRuntimeTest {
    @Test fun remoteDimensionMismatchFailsBeforeSuccessIsRecorded() {
        for (declared in listOf(0, 2)) {
            val ledger = EmbeddingRequestLedger()
            var calls = 0
            val host = object : IEmbeddingHost.Stub() {
                override fun pid() = 42
                override fun processName() = "test"
                override fun closeEngine() = Unit
                override fun initialize(modelPath: String, cachePath: String, backend: String, cpuThreads: Int) = declared
                override fun compute(
                    requestId: String, requestDigest: String, modelId: String, modelSha256: String,
                    modelPath: String, cachePath: String, backend: String, cpuThreads: Int, text: String,
                ): FloatArray {
                    calls++
                    return FloatArray(if (text == "valid") 2 else 3) { 0.5f }
                }
            }
            EmbeddingRemoteEngine(
                host, 42, "test", {}, {}, ledger, "model", "a".repeat(64), "/m", "/c", "CPU", 1,
            ).use { remote ->
                remote.initialize()
                if (declared == 0) remote.compute("valid", "learn")
                val failure = runCatching { remote.compute("wrong", "bad") }.exceptionOrNull()
                assertEquals("EMBEDDING_DIMENSION_MISMATCH", failure?.message)
                assertEquals(EmbeddingRequestOutcome.FAILED, ledger.outcome("bad"))
                val count = calls
                val repeated = runCatching { remote.compute("wrong", "bad") }.exceptionOrNull()
                assertEquals("EMBEDDING_REQUEST_NO_REPLAY", repeated?.message)
                assertEquals(count, calls)
                assertEquals(2, remote.compute("valid", "good").size)
                assertEquals(EmbeddingRequestOutcome.SUCCESS, ledger.outcome("good"))
            }
        }
    }

    @Test fun incompatibleVectorNeverBecomesAValidModelResult() = runBlocking<Unit> {
        val file = File.createTempFile("embedding-dimension", ".litertlm")
        val fake = object : LocalEmbeddingRuntime.Engine {
            override val modelDimension = 3
            override fun initialize() = Unit
            override fun compute(text: String) = floatArrayOf(1f, 2f)
            override fun close() = Unit
        }
        try {
            LocalEmbeddingRuntime.withTestEngine({ _, _, _ -> fake }, {
                val failure = runCatching {
                    LocalEmbeddingRuntime.embed(RuntimeEnvironment.getApplication(), testRecord(file), "invalid")
                }.exceptionOrNull()
                assertEquals("EMBEDDING_DIMENSION_MISMATCH", failure?.message)
                assertEquals(false, LocalEmbeddingRuntime.state.value.metrics?.successful)
            })
        } finally {
            file.delete()
        }
    }


    @Test fun fakeEngineComputesVectorAndStopsWithMetrics() = runBlocking<Unit> {
        val file = File.createTempFile("embedding-fixture", ".litertlm")
        var closed = false
        val fake = object : LocalEmbeddingRuntime.Engine {
            override fun initialize() = Unit
            override fun compute(text: String) = floatArrayOf(.1f, .2f)
            override fun close() { closed = true }
        }
        val context = RuntimeEnvironment.getApplication()
        val record = testRecord(file)
        LocalEmbeddingRuntime.withTestEngine({ _, _, _: Backend -> fake }, { 
            LocalEmbeddingRuntime.warmUp(context, record)
            val result = LocalEmbeddingRuntime.embed(context, record, "hello")
            assertArrayEquals(floatArrayOf(.1f, .2f), result.vector, 0f)
            assertEquals(2, result.dimension)
            assertEquals(2, LocalEmbeddingRuntime.state.value.metrics?.vectorDimension)
            LocalEmbeddingRuntime.stop(record.id)
        }, inspect = { 2 }, resolve = { _, _ -> file })
        assertTrue(closed)
        file.delete()
    }

    @Test fun stopCancelsInFlightEmbeddingAndClosesOwner() = runBlocking<Unit> {
        val file = File.createTempFile("embedding-fixture", ".litertlm")
        val entered = CompletableDeferred<Unit>()
        val allowComputeToFinish = CountDownLatch(1)
        var closed = false
        val fake = object : LocalEmbeddingRuntime.Engine {
            override fun initialize() = Unit
            override fun compute(text: String): FloatArray {
                entered.complete(Unit)
                check(allowComputeToFinish.await(5, TimeUnit.SECONDS))
                return floatArrayOf(1f)
            }
            override fun close() { closed = true }
        }
        val context = RuntimeEnvironment.getApplication()
        val record = testRecord(file)
        LocalEmbeddingRuntime.withTestEngine({ _, _, _: Backend -> fake }, {
            val work = async { LocalEmbeddingRuntime.embed(context, record, "cancel") }
            withTimeout(5_000) { entered.await() }
            // Stop marks the owner cancelled before suspending on the runtime lock.
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { LocalEmbeddingRuntime.stop(record.id) }
            allowComputeToFinish.countDown()
            withTimeout(5_000) {
                stopped.await()
                work.join()
            }
            assertTrue(work.isCancelled)
            assertTrue(closed)
        }, inspect = { 1 }, resolve = { _, _ -> file })
        file.delete()
    }

    @Test fun statusJsonExcludesVectorData() {
        val json = LocalEmbeddingRuntimeSnapshot(recordId = "embedding", phase = LocalEmbeddingRuntimePhase.READY, activeBackend = "CPU", dimension = 384).json()
        assertEquals("embedding", json.getString("recordId"))
        assertEquals(384, json.getInt("dimension"))
        assertFalse(json.has("vector"))
        assertFalse(json.has("input"))
    }

    @Test fun deadEmbeddingEngineClosesBeforeClearingAndPreservesDisconnectMessage() = runBlocking<Unit> {
        val file = File.createTempFile("embedding-dead", ".litertlm")
        var engineAlive = true
        var closeCount = 0
        val fake = object : LocalEmbeddingRuntime.Engine {
            override val alive: Boolean get() = engineAlive
            override fun initialize() = Unit
            override fun compute(text: String): FloatArray {
                engineAlive = false
                throw DeadObjectException("raw binder dead")
            }
            override fun close() { closeCount++ }
        }
        val context = RuntimeEnvironment.getApplication()
        val record = testRecord(file)
        try {
            LocalEmbeddingRuntime.withTestEngine({ _, _, _: Backend -> fake }, {
                val failure = runCatching { LocalEmbeddingRuntime.embed(context, record, "boom") }.exceptionOrNull()
                assertTrue(failure is DeadObjectException)
                assertEquals("Dead engine must be closed/unbound to prevent :embedding zombie respawn", 1, closeCount)
                assertNull(LocalEmbeddingRuntime.activeRecordId())
                assertEquals(LocalEmbeddingRuntimePhase.FAILED, LocalEmbeddingRuntime.state.value.phase)
                assertEquals(LocalEmbeddingRuntime.HOST_DISCONNECTED_MESSAGE, LocalEmbeddingRuntime.state.value.message)
                assertEquals("EMBEDDING_OUTCOME_UNKNOWN", LocalEmbeddingRuntime.state.value.metrics?.failureCode)
            }, inspect = { 2 }, resolve = { _, _ -> file })
        } finally {
            file.delete()
        }
    }

    @Test fun staleDisconnectCallbackNeverClobbersFreshlyReloadedHealthyEngine() = runBlocking<Unit> {
        val file = File.createTempFile("embedding-stale", ".litertlm")
        var alive1 = true
        var closed1 = 0
        var alive2 = true
        var closed2 = 0
        val engine1 = object : LocalEmbeddingRuntime.Engine {
            override val alive: Boolean get() = alive1
            override fun initialize() = Unit
            override fun compute(text: String) = floatArrayOf(1f, 0f)
            override fun close() { closed1++ }
        }
        val engine2 = object : LocalEmbeddingRuntime.Engine {
            override val alive: Boolean get() = alive2
            override fun initialize() = Unit
            override fun compute(text: String) = floatArrayOf(0f, 1f)
            override fun close() { closed2++ }
        }
        var creates = 0
        val context = RuntimeEnvironment.getApplication()
        val record = testRecord(file)
        try {
            LocalEmbeddingRuntime.withTestEngine({ _, _, _: Backend ->
                if (++creates == 1) engine1 else engine2
            }, {
                LocalEmbeddingRuntime.warmUp(context, record)
                alive1 = false
                // Reload brings up healthy engine2 while engine1's disconnect callback is still delayed.
                LocalEmbeddingRuntime.warmUp(context, record)
                assertEquals(2, creates)
                assertEquals(LocalEmbeddingRuntimePhase.READY, LocalEmbeddingRuntime.state.value.phase)

                // Delayed disconnect from obsolete engine1 must NOT clobber healthy engine2.
                LocalEmbeddingRuntime.handleHostDisconnected(record.id, disconnectedEngine = engine1)
                assertEquals(0, closed2)
                assertEquals(record.id, LocalEmbeddingRuntime.activeRecordId())
                assertEquals(LocalEmbeddingRuntimePhase.READY, LocalEmbeddingRuntime.state.value.phase)

                // Genuine disconnect of active engine2 closes it and marks FAILED cleanly.
                alive2 = false
                LocalEmbeddingRuntime.handleHostDisconnected(record.id, disconnectedEngine = engine2)
                assertEquals(1, closed2)
                assertNull(LocalEmbeddingRuntime.activeRecordId())
                assertEquals(LocalEmbeddingRuntimePhase.FAILED, LocalEmbeddingRuntime.state.value.phase)
                assertEquals(LocalEmbeddingRuntime.HOST_DISCONNECTED_MESSAGE, LocalEmbeddingRuntime.state.value.message)
            }, inspect = { 2 }, resolve = { _, _ -> file })
            assertTrue(closed1 >= 1)
        } finally {
            file.delete()
        }
    }

    @Test fun embedForwardsStableRequestIdAndEnsureLoadedHonorsMemoryPlan() = runBlocking<Unit> {
        val file = File.createTempFile("embedding-req", ".litertlm")
        var observedRequestId: String? = null
        val fake = object : LocalEmbeddingRuntime.Engine {
            override fun initialize() = Unit
            override fun compute(text: String) = floatArrayOf(0.5f)
            override fun compute(text: String, requestId: String): FloatArray {
                observedRequestId = requestId
                return floatArrayOf(0.5f)
            }
            override fun close() = Unit
        }
        val context = RuntimeEnvironment.getApplication()
        val record = testRecord(file)
        val am = context.getSystemService(ActivityManager::class.java)
        try {
            LocalEmbeddingRuntime.withTestEngine({ _, _, _: Backend -> fake }, {
                LocalEmbeddingRuntime.embed(context, record, "stable-id-text", requestId = "req-stable-42")
                assertEquals("req-stable-42", observedRequestId)
                LocalEmbeddingRuntime.stop(record.id)

                // Simulate real low-memory device where MemoryPlan must reject loading before entering JNI.
                shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply {
                    totalMem = 4L * 1024L * 1024L * 1024L
                    availMem = 64L * 1024L * 1024L
                    lowMemory = true
                })
                val oom = runCatching { LocalEmbeddingRuntime.warmUpDirect(context, record) }.exceptionOrNull()
                assertTrue("Expected memoryPlan OOM guard", oom is IllegalStateException && oom.message.orEmpty().contains("可用内存不足"))
            }, inspect = { 1 }, resolve = { _, _ -> file })
        } finally {
            shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo())
            file.delete()
        }
    }

    private fun testRecord(file: File) = LocalModelRecord(
        id = "embedding-test", displayName = "Embedding test", fileName = file.absolutePath,
        format = LocalModelFormat.LITERT_LM, sizeBytes = 1, sha256 = "a".repeat(64),
        inputModalities = listOf(Model.TEXT_MODALITY), outputModalities = listOf("embedding"),
    )
}
