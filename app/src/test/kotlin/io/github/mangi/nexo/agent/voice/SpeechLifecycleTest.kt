package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import android.app.Application
import android.os.Looper
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36, 37], application = Application::class)
class SpeechLifecycleTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val results = mutableListOf<String>()
    private val sessions = mutableListOf<FakeStreamSession>()
    private val phases = mutableListOf<RuntimePhase>()
    private lateinit var controller: SpeechInputController

    @Before fun setup() {
        controller = createController()
    }

    @After fun close() {
        controller.cancel()
        scope.cancel()
    }

    private fun createController(
        automaticEndpoint: Boolean = false,
        refiner: SpeechTranscriptRefiner = SpeechTranscriptRefiner(),
    ): SpeechInputController {
        var pending: FakeStreamSession? = null
        return SpeechInputController(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            automaticEndpoint = automaticEndpoint,
            refiner = refiner,
            measurePhase = { phase, block -> phases += phase; block() },
            createRecorder = { FakeStreamSession().also { pending = it; sessions += it } },
            recognizeStream = { _, _, _, onReady, onPreview, onEndpoint, endpointSilenceMs ->
                val session = checkNotNull(pending)
                pending = null
                session.attach(onReady, onPreview, onEndpoint, endpointSilenceMs)
                session.awaitTranscript()
            },
            onResult = results::add,
        )
    }

    private fun start(
        target: SpeechInputController = controller,
        settings: SpeechSettings = SpeechSettings(),
        holdToTalk: Boolean = false,
    ): FakeStreamSession {
        val previousSessionCount = sessions.size
        target.start(
            settings = settings,
            credentials = SpeechCredentials(qwenAsr = "test-key", doubaoAsr = "test-key"),
            holdToTalk = holdToTalk,
        )
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (sessions.size == previousSessionCount && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return sessions.getOrNull(previousSessionCount)
            ?: error("Speech recognition session was not created: ${target.state.value}")
    }

    private fun awaitMainCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun dictationWaitsForUserConfirmationBeforeSubmitting() {
        val session = start()
        session.emitPreview("可编辑的草稿")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(results.isEmpty())
        assertEquals("可编辑的草稿", controller.state.value.preview)
        controller.finish()
        controller.finish()
        session.complete("可编辑的草稿")
        awaitMainCondition { !controller.state.value.active }
        assertEquals(listOf("可编辑的草稿"), results)
        assertTrue(RuntimePhase.VOICE_CAPTURE_AND_ASR in phases)
        assertFalse(controller.state.value.active)
    }

    @Test fun canceledSessionCannotSubmitOrReplaceNewPreview() {
        val old = start()
        controller.cancel()
        val current = start()
        old.emitPreview("旧草稿")
        old.complete("旧结果")
        current.emitPreview("新草稿")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("新草稿", controller.state.value.preview)
        controller.finish()
        current.complete("新结果")
        awaitMainCondition { !controller.state.value.active }
        assertEquals(listOf("新结果"), results)
    }

    @Test fun closingOwnerReleasesRecognition() {
        val session = start()
        controller.cancel()
        session.complete("迟到")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(session.canceled)
        assertTrue(results.isEmpty())
        assertNull(controller.state.value.error)
    }

    @Test fun anotherAudioOwnerInterruptsRecording() {
        val session = start()
        val lease = SpeechAudioLease(RuntimeEnvironment.getApplication()) {}
        try {
            lease.acquire(playback = false)
            assertTrue(session.canceled)
            assertFalse(controller.state.value.active)
        } finally {
            lease.close()
        }
    }

    @Test
    fun leaseCloseRemovesOwnerEvenWhenReceiverUnregisterFails() {
        val app = RuntimeEnvironment.getApplication()
        val lease = SpeechAudioLease(app) {}
        lease.acquire(playback = false)
        val receiverField = SpeechAudioLease::class.java.getDeclaredField("receiver").apply { isAccessible = true }
        val receiver = receiverField.get(lease) as android.content.BroadcastReceiver
        app.unregisterReceiver(receiver)
        try {
            assertThrows(IllegalArgumentException::class.java) { lease.close() }
            assertFalse(SpeechAudioLease.occupied.value)
            lease.close()
            assertFalse(SpeechAudioLease.occupied.value)
        } finally {
            // close is idempotent after its cleanup pass, including this intentionally faulty receiver.
        }
    }

    @Test fun inputCancelResetsStateWhenLeaseCloseThrows() {
        start()
        val leaseField = SpeechInputController::class.java.getDeclaredField("lease").apply { isAccessible = true }
        val lease = leaseField.get(controller) as SpeechAudioLease
        val receiverField = SpeechAudioLease::class.java.getDeclaredField("receiver").apply { isAccessible = true }
        RuntimeEnvironment.getApplication().unregisterReceiver(receiverField.get(lease) as android.content.BroadcastReceiver)

        controller.cancel()

        assertFalse(controller.state.value.active)
        assertNull(controller.state.value.error)
        assertFalse(SpeechAudioLease.occupied.value)
    }

    @Test fun ownerCancellationReleasesRecorder() {
        val session = start()
        scope.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(session.canceled)
    }

    @Test fun frameForwardingFailureReachesRecognitionAndReleasesCapture() {
        var beforeCapture = 0
        var afterCapture = 0
        var recorder: FailingFrameCapture? = null
        val failureController = SpeechInputController(
            context = RuntimeEnvironment.getApplication(),
            scope = scope,
            beforeCapture = { beforeCapture++ },
            measurePhase = { phase, block -> phases += phase; block() },
            afterCapture = { afterCapture++ },
            createRecorder = { FailingFrameCapture().also { recorder = it } },
            recognizeStream = { _, _, frames, onReady, _, _, _ ->
                onReady()
                for (frame in frames) Unit
                "should not complete"
            },
            onResult = results::add,
        )
        try {
            failureController.start(
                settings = SpeechSettings(asr = AsrProvider.QWEN_REALTIME),
                credentials = SpeechCredentials(qwenAsr = "test-key"),
            )
            val deadline = System.nanoTime() + 3_000_000_000
            while (failureController.state.value.error == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(1)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Microphone failed", failureController.state.value.error)
            assertTrue(results.isEmpty())
            assertTrue(checkNotNull(recorder).canceled)
            assertEquals(1, beforeCapture)
            assertEquals(1, afterCapture)
        } finally {
            failureController.cancel()
        }
    }

    @Test fun disabledRecognitionDoesNotAcquireAudioOrRequireCloudCredentials() {
        var interrupted = false
        val lease = SpeechAudioLease(RuntimeEnvironment.getApplication()) { interrupted = true }
        try {
            lease.acquire(playback = false)
            for (provider in AsrProvider.entries) {
                controller.start(SpeechSettings(asr = provider, recognitionEnabled = false))
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(controller.state.value.active)
                assertNull(controller.state.value.error)
                assertTrue(results.isEmpty())
                assertFalse(interrupted)
            }
        } finally {
            lease.close()
        }
    }

    @Test fun disablingAnActiveSessionDiscardsLateRecognitionResults() {
        val session = start()
        controller.start(SpeechSettings(recognitionEnabled = false))
        shadowOf(Looper.getMainLooper()).idle()
        session.complete("迟到的旧识别")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(session.canceled)
        assertFalse(controller.state.value.active)
        assertTrue(results.isEmpty())
    }

    @Test fun overlayEndsFromCapturedPcmWithoutServerEndpoint() {
        val overlay = createController(automaticEndpoint = true)
        try {
            val session = start(overlay)
            val voice = ByteArray(640) { if (it % 2 == 0) 0 else 16 }
            repeat(15) { assertTrue(session.frames.trySend(voice).isSuccess) }
            assertFalse(session.finished)
            repeat(50) { session.frames.trySend(ByteArray(640)) }
            awaitMainCondition { session.finished }
            session.complete("语音结束")
            awaitMainCondition { !overlay.state.value.active }
            assertEquals(listOf("语音结束"), results)
        } finally {
            overlay.cancel()
        }
    }

    @Test fun overlaySubmitsAfterPauseByDefault() {
        val overlay = createController(automaticEndpoint = true)
        try {
            val session = start(overlay, SpeechSettings())
            assertEquals(SpeechSettings.DEFAULT_AUTO_SEND_SILENCE_MS, session.endpointSilenceMs)
            session.serverEndpoint("打开设置")
            awaitMainCondition { !overlay.state.value.active }
            assertTrue(session.finished)
            assertEquals(listOf("打开设置"), results)
        } finally {
            overlay.cancel()
        }
    }

    @Test fun overlayWaitsWhenAutoSendIsOffOrHoldingToTalk() {
        listOf(
            SpeechSettings(autoSendSilenceMs = 0) to false,
            SpeechSettings() to true,
        ).forEach { (settings, hold) ->
            val overlay = createController(automaticEndpoint = true)
            try {
                val session = start(overlay, settings, holdToTalk = hold)
                assertEquals(0, session.endpointSilenceMs)
                session.emitPreview("还没说完")
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse(session.finished)
                assertTrue(results.isEmpty())
                overlay.finish()
                session.complete("还没说完")
                awaitMainCondition { !overlay.state.value.active }
                assertTrue(session.finished)
                assertEquals(listOf("还没说完"), results)
            } finally {
                overlay.cancel()
                results.clear()
            }
        }
    }

    @Test fun refinedTextReplacesTranscriptAndFailureKeepsOriginal() {
        fun refiner(reply: () -> String) = SpeechTranscriptRefiner(
            loadConfig = {
                io.github.mangi.nexo.agent.model.ModelConfig(
                    baseUrl = "https://fixture.invalid/v1", apiKey = "fixture", model = "fixture", systemPrompt = "",
                )
            },
            runTask = { request, _ ->
                io.github.mangi.nexo.agent.runtime.AgentRuntimeWire.RunResult(request.runId, true, reply())
            },
        )
        listOf(
            refiner { "用 Python 写脚本" } to "用 Python 写脚本",
            refiner { throw java.io.IOException("offline") } to "用配森写脚本",
        ).forEach { (refiner, expected) ->
            val overlay = createController(automaticEndpoint = true, refiner = refiner)
            try {
                val session = start(overlay, SpeechSettings(refineTranscript = true))
                session.serverEndpoint("用配森写脚本")
                val deadline = System.nanoTime() + 3_000_000_000
                while (results.isEmpty() && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(1)
                }
                assertEquals(listOf(expected), results)
                assertFalse(overlay.state.value.active)
            } finally {
                overlay.cancel()
                results.clear()
            }
        }
    }

    private class FakeStreamSession : SpeechAudioCapture {
        override val frames = Channel<ByteArray>(Channel.UNLIMITED)
        private val stopSignal = CompletableDeferred<Unit>()
        private val transcript = CompletableDeferred<String>()
        private var previewCallback: (String) -> Unit = {}
        private var endpointCallback: () -> Unit = {}
        var endpointSilenceMs = -1
            private set
        @Volatile var finished = false
            private set
        var canceled = false
            private set

        fun attach(
            onReady: () -> Unit,
            onPreview: (String) -> Unit,
            onEndpoint: () -> Unit,
            endpointSilenceMs: Int,
        ) {
            previewCallback = onPreview
            endpointCallback = onEndpoint
            this.endpointSilenceMs = endpointSilenceMs
            onReady()
        }

        override suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit) {
            onReady()
            try {
                stopSignal.await()
            } finally {
                frames.close()
            }
        }

        fun emitPreview(text: String) {
            if (!canceled) previewCallback(text)
        }

        fun serverEndpoint(text: String) {
            if (canceled) return
            previewCallback(text)
            if (endpointSilenceMs > 0) {
                endpointCallback()
                transcript.complete(text)
            }
        }

        fun complete(text: String) {
            if (!canceled) transcript.complete(text)
        }

        suspend fun awaitTranscript(): String = transcript.await()

        override fun finish() {
            finished = true
            stopSignal.complete(Unit)
        }

        override fun cancel() {
            canceled = true
            finish()
            frames.cancel()
        }
    }

    private class FailingFrameCapture : SpeechAudioCapture {
        override val frames = Channel<ByteArray>(Channel.UNLIMITED)
        var canceled = false
            private set

        init { frames.close(SpeechFailure(SpeechErrorCode.AUDIO, "Microphone failed")) }

        override suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit) {
            onReady()
        }

        override fun finish() = Unit
        override fun cancel() { canceled = true; frames.cancel() }
    }
}
