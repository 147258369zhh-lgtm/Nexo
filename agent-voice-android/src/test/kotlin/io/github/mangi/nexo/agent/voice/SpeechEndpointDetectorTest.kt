package io.github.mangi.nexo.agent.voice

import java.io.File
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.robolectric.RuntimeEnvironment
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SpeechEndpointDetectorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun installWaitsForModelCheckInsteadOfDroppingUserRequest() = runBlocking {
        val field = SpeechEndpointModels::class.java.getDeclaredField("installing")
        field.isAccessible = true
        val lock = field.get(SpeechEndpointModels) as kotlinx.coroutines.sync.Mutex
        lock.lock()
        try {
            val job = launch { SpeechEndpointModels.install(RuntimeEnvironment.getApplication()) }
            kotlinx.coroutines.yield()
            assertTrue(job.isActive)
            job.cancel()
            job.join()
        } finally {
            lock.unlock()
        }
    }

    @Test
    fun individualDownloadDoesNotTouchTheOtherModelAndCanBeRetried() = runBlocking {
        val models = SpeechEndpointModels
        val initialTurn = models.states.value.turn
        val requests = mutableListOf<String>()
        models.installModels(SpeechEndpointModel.SILERO_VAD) {
            requests += it.name
            assertEquals(SpeechModelStatus.DOWNLOADING, models.states.value.vad.status)
            throw java.io.IOException("offline")
        }
        assertEquals(SpeechModelState(SpeechModelStatus.FAILED, "offline"), models.states.value.vad)
        models.installModels(SpeechEndpointModel.SILERO_VAD) { requests += it.name }
        assertEquals(listOf("silero_vad.onnx", "silero_vad.onnx"), requests)
        assertEquals(SpeechModelStatus.READY, models.states.value.vad.status)
        assertEquals(initialTurn, models.states.value.turn)
        val result = runCatching {
            models.installModels(SpeechEndpointModel.SMART_TURN) {
                assertEquals("smart-turn-v3.2-cpu.onnx", it.name)
                throw kotlinx.coroutines.CancellationException("leave settings")
            }
        }
        assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(initialTurn, models.states.value.turn)
        assertEquals(SpeechModelStatus.READY, models.states.value.vad.status)
        models.installModels(null) { requests += it.name }
        assertEquals(listOf("silero_vad.onnx", "smart-turn-v3.2-cpu.onnx"), requests.takeLast(2))
        assertEquals(SpeechModelStatus.READY, models.states.value.turn.status)
    }

    @Test
    fun missingModelUsesEnergyAndPreservesPartialFrames() {
        val detector = SpeechEndpointDetector()
        repeat(10) { assertFalse(detector.accept(FloatArray(320) { 0.1f })) }
        repeat(19) { assertFalse(detector.accept(FloatArray(320))) }
        assertTrue(detector.accept(FloatArray(320)))
        assertFalse(detector.accept(FloatArray(512)))
        detector.close()
    }

    @Test
    fun corruptAndMissingModelsFailVerification() {
        assertFalse(SileroVadModel.verified(File(temporary.root, "missing")))
        val corrupt = temporary.newFile("silero.onnx")
        corrupt.writeText("invalid")
        assertFalse(SileroVadModel.verified(corrupt))
    }

    @Test
    fun modelStatusReportsMissingAndCorruptFiles() = runBlocking {
        val base = RuntimeEnvironment.getApplication()
        val context = object : android.content.ContextWrapper(base) {
            override fun getNoBackupFilesDir(): File = temporary.root
        }
        val directory = File(temporary.root, "speech-endpoints").apply { mkdirs() }
        File(directory, "silero_vad.onnx").writeText("corrupt")
        SpeechEndpointModels.refresh(context)
        assertEquals(SpeechModelStatus.MISSING, SpeechEndpointModels.states.value.vad.status)
        assertEquals(SpeechModelStatus.MISSING, SpeechEndpointModels.states.value.turn.status)
    }

    private val voice = FloatArray(512) { 0.2f }
    private val quiet = FloatArray(512)
    private val score: (FloatArray) -> Float = { if (it.first() > 0f) 0.95f else 0.01f }

    @Test
    fun smartTurnWaitsForContinuationAndScoresOnlyOncePerPause() {
        var calls = 0
        var closed = 0
        val detector = SpeechEndpointDetector(score, { audio ->
            assertTrue(audio.size in 1..128_000)
            assertTrue(audio.last() > 0f)
            ++calls == 2
        }) { closed++ }
        repeat(65) { assertFalse(detector.accept(quiet)) }
        repeat(3) { assertFalse(detector.accept(voice)) }
        repeat(65) { assertFalse(detector.accept(quiet)) }
        repeat(270) { assertFalse(detector.accept(voice)) }
        repeat(32) { assertFalse(detector.accept(quiet)) }
        repeat(10) { assertFalse(detector.accept(voice)) }
        repeat(9) { assertFalse(detector.accept(quiet)) }
        assertTrue(detector.accept(quiet))
        detector.close()
        detector.close()
        org.junit.Assert.assertEquals(1, closed)
        org.junit.Assert.assertEquals(2, calls)
    }

    @Test
    fun incompleteHasBoundedWaitAndMissingSmartUsesVadOnly() {
        val undecided = SpeechEndpointDetector(score, { false }, 1_000)
        repeat(10) { assertFalse(undecided.accept(voice)) }
        repeat(31) { assertFalse(undecided.accept(quiet)) }
        assertTrue(undecided.accept(quiet))
        val partial = SpeechEndpointDetector(score)
        repeat(10) { assertFalse(partial.accept(voice)) }
        repeat(12) { assertFalse(partial.accept(quiet)) }
        assertTrue(partial.accept(quiet))
    }

    @Test
    fun configuredLimitCapsEnergyAndVadOnlyPaths() {
        for (detector in listOf(SpeechEndpointDetector(limitMs = 200), SpeechEndpointDetector(score, limitMs = 200))) {
            repeat(10) { assertFalse(detector.accept(voice)) }
            repeat(6) { assertFalse(detector.accept(quiet)) }
            assertTrue(detector.accept(quiet))
            detector.close()
        }
    }

    @Test
    fun cancellingDownloadClosesCallAndDoesNotInstallPartialFile() = kotlinx.coroutines.runBlocking {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).apply { soTimeout = 8_000 }
        val connected = java.util.concurrent.CountDownLatch(1)
        val serverThread = Thread {
            server.accept().use { socket ->
                socket.soTimeout = 8_000
                socket.getInputStream().bufferedReader().let { input ->
                    while (!input.readLine().isNullOrEmpty()) { }
                }
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\nx".toByteArray())
                socket.getOutputStream().flush()
                connected.countDown()
                while (socket.getInputStream().read() != -1) { }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()
        try {
            val model = EndpointModel("cancelled.onnx", "http://127.0.0.1:${server.localPort}/model", "unused", 100_000)
            val job = launch(kotlinx.coroutines.Dispatchers.IO) { model.download(temporary.root) }
            assertTrue(connected.await(5, java.util.concurrent.TimeUnit.SECONDS))
            job.cancel()
            job.join()
            serverThread.join(5_000)
            assertFalse(serverThread.isAlive)
            assertFalse(File(temporary.root, "cancelled.onnx").exists())
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (temporary.root.listFiles().orEmpty().any { it.name.endsWith(".download") } && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertTrue(temporary.root.listFiles().orEmpty().none { it.name.endsWith(".download") })
        } finally {
            server.close()
        }
    }

    @Test
    fun vadExceptionMidUtteranceKeepsSpeechClock() {
        val detector = SpeechEndpointDetector({ input ->
            if (input.first() == 0f) error("inference failed")
            1f
        })
        repeat(10) { assertFalse(detector.accept(voice)) }
        repeat(12) { assertFalse(detector.accept(quiet)) }
        assertTrue(detector.accept(quiet))
    }
}
