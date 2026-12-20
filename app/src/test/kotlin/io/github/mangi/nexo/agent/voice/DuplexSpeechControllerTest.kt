package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.BargeInMonitor
import io.github.zhh_lgtm.nexo.voice.BargeInMonitorStatus
import android.app.Application
import android.os.Looper
import io.github.mangi.nexo.data.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DuplexSpeechControllerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private class Monitor : BargeInMonitor {
        lateinit var frames: (ByteArray) -> Unit
        lateinit var ended: () -> Unit
        lateinit var trigger: () -> Unit
        var stopped = false
        var available = true
        override fun start(onArmed: (BargeInMonitorStatus) -> Unit, onLevel: (Float) -> Unit, onTriggered: () -> Unit) {
            trigger = onTriggered; onArmed(BargeInMonitorStatus(available, "AEC", if (available) null else "No AEC"))
        }
        override fun stop() { stopped = true }
        override suspend fun awaitStopped(timeoutMs: Long) = Unit
    }

    private fun until(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000
        while (!condition() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(3) }
        assertTrue(condition())
    }

    @Test fun actualAsrCanListenWhilePlaybackKeepsItsLeaseAndInterruptsOnlyOnRecognizedText() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val group = Any(); val monitor = Monitor()
        var playing = true; var interrupted = 0; var playbackCanceled = false
        val results = mutableListOf<String>(); val received = mutableListOf<Byte>()
        val recognize = CompletableDeferred<Unit>()
        val foreground = mutableListOf<Boolean>()
        val playbackLease = SpeechAudioLease(app, duplexGroup = group) { playbackCanceled = true }
        lateinit var duplex: DuplexSpeechController
        val input = SpeechInputController(app, scope, duplexAudioGroup = group,
            createRecorder = { error("Duplex must share the AEC capture") },
            recognizeStream = { _, _, frames, ready, preview, _, _ ->
                ready()
                for (frame in frames) { received += frame.toList(); recognize.await(); preview("recognized user speech") }
                "recognized user speech"
            }, onResult = { text -> results += text; duplex.recognitionFinished() })
        duplex = DuplexSpeechController(app, scope, group, foreground::add,
            onUtterance = { capture -> input.start(SpeechSettings(), SpeechCredentials(qwenAsr = "fixture"), capturedAudio = capture) },
            onInterrupted = { interrupted++; playing = false }, onUnavailable = { fail(it) }, playbackActive = { playing },
            monitorFactory = { frames, ended, _ -> monitor.apply { this.frames = frames; this.ended = ended } })
        val observation = scope.launch { input.state.collect { if (it.preview.isNotBlank()) duplex.transcript(it.preview) } }
        try {
            duplex.start(); playbackLease.acquire(false)
            monitor.frames(byteArrayOf(1, 2, 3, 4)); monitor.trigger()
            assertFalse(playbackCanceled)
            assertEquals(0, interrupted)
            recognize.complete(Unit)
            monitor.frames(byteArrayOf(5, 6))
            until { interrupted == 1 }
            assertTrue(duplex.active); assertTrue(duplex.userSpeaking)
            assertFalse(monitor.stopped); assertFalse(playbackCanceled)
            monitor.ended()
            until { results.size == 1 }
            assertEquals(listOf<Byte>(1, 2, 3, 4, 5, 6), received)
            assertTrue(duplex.active); assertFalse(duplex.userSpeaking)
            monitor.frames(byteArrayOf(7, 8)); monitor.trigger(); monitor.frames(byteArrayOf(9, 10)); monitor.ended()
            until { results.size == 2 }
            assertEquals(1, interrupted)
            assertEquals(listOf(true), foreground)
        } finally { input.cancel(); duplex.stop(); observation.cancel(); playbackLease.close(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900)); scope.cancel() }
        assertTrue(monitor.stopped); assertEquals(listOf(true, false), foreground)
        assertFalse(SpeechAudioLease.occupied.value)
    }

    @Test fun recognitionCompletionRearmsAfterCaptureFinishesAndRejectsOverlappingTriggers() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val monitor = Monitor()
        val captures = mutableListOf<io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture>()
        val duplex = DuplexSpeechController(app, scope, Any(), {}, captures::add, {}, { fail(it) }, { false },
            monitorFactory = { frames, ended, _ -> monitor.apply { this.frames = frames; this.ended = ended } })
        try {
            duplex.start()
            monitor.frames(byteArrayOf(1, 2))
            monitor.trigger()
            assertEquals(1, captures.size)
            captures.single().finish()
            monitor.trigger()
            assertEquals(1, captures.size)
            duplex.recognitionFinished()
            monitor.frames(byteArrayOf(3, 4))
            monitor.trigger()
            assertEquals(2, captures.size)
        } finally {
            duplex.stop()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900))
            scope.cancel()
        }
    }

    @Test fun unrelatedAudioOwnerStopsTheDuplexCaptureAndUnavailableAecCannotPretendToListen() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val monitor = Monitor(); val errors = mutableListOf<String>()
        val duplex = DuplexSpeechController(app, scope, Any(), {}, { fail("No speech expected") }, {}, errors::add, { false },
            monitorFactory = { frames, ended, _ -> monitor.apply { this.frames = frames; this.ended = ended } })
        val outside = SpeechAudioLease(app) {}
        try {
            duplex.start(); assertTrue(duplex.active)
            outside.acquire(false)
            until { !duplex.active && monitor.stopped }
            outside.close()
            monitor.available = false
            duplex.start()
            assertFalse(duplex.active); assertEquals(listOf("No AEC"), errors)
        } finally { outside.close(); duplex.stop(); shadowOf(Looper.getMainLooper()).idle(); scope.cancel() }
    }

    @Test fun restartingBeforeOldCaptureClosesReleasesEachForegroundReservationExactlyOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var reservations = 0
        val duplex = DuplexSpeechController(app, scope, Any(), { active -> reservations += if (active) 1 else -1 },
            {}, {}, { fail(it) }, { false }, monitorFactory = { _, _, _ -> object : BargeInMonitor {
                override fun start(onArmed: (BargeInMonitorStatus) -> Unit, onLevel: (Float) -> Unit, onTriggered: () -> Unit) { onArmed(BargeInMonitorStatus(true)) }
                override fun stop() = Unit
                override suspend fun awaitStopped(timeoutMs: Long) { delay(100) }
            } })
        try {
            duplex.start(); assertEquals(1, reservations)
            duplex.stop(); duplex.start(); assertEquals(2, reservations)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertEquals(1, reservations)
            duplex.stop(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertEquals(0, reservations)
            assertFalse(SpeechAudioLease.occupied.value)
        } finally { duplex.stop(); scope.cancel() }
    }

    @Test fun leaseCleanupFailureStillReleasesForegroundReservation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = this.app
        var reservations = 0
        val duplex = DuplexSpeechController(app, scope, Any(), { active -> reservations += if (active) 1 else -1 },
            {}, {}, { fail(it) }, { false }, monitorFactory = { _, _, _ -> object : BargeInMonitor {
                override fun start(onArmed: (BargeInMonitorStatus) -> Unit, onLevel: (Float) -> Unit, onTriggered: () -> Unit) { onArmed(BargeInMonitorStatus(true)) }
                override fun stop() = Unit
                override suspend fun awaitStopped(timeoutMs: Long) = Unit
            } })
        try {
            duplex.start()
            val field = DuplexSpeechController::class.java.getDeclaredField("lease").apply { isAccessible = true }
            val lease = field.get(duplex) as SpeechAudioLease
            val receiverField = SpeechAudioLease::class.java.getDeclaredField("receiver").apply { isAccessible = true }
            app.unregisterReceiver(receiverField.get(lease) as android.content.BroadcastReceiver)
            duplex.stop()
            shadowOf(Looper.getMainLooper()).idle()
            runBlocking { duplex.awaitStopped() }
            assertEquals(0, reservations)
            assertFalse(duplex.active)
            assertFalse(SpeechAudioLease.occupied.value)
        } finally { duplex.stop(); scope.cancel() }
    }

    @Test fun synchronousFastExitInSpeechInputStillResetsDuplexRecognizingState() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val group = Any()
        val monitor = Monitor()
        var utteranceCount = 0
        lateinit var duplex: DuplexSpeechController
        val input = SpeechInputController(
            context = app,
            scope = scope,
            duplexAudioGroup = group,
            createRecorder = { error("Duplex must share capture") },
            onSessionFinished = { duplex.recognitionFinished() },
            onResult = { fail("Disabled recognition should not emit a result") },
        )
        duplex = DuplexSpeechController(
            context = app,
            scope = scope,
            audioGroup = group,
            foreground = {},
            onUtterance = { capture ->
                utteranceCount++
                // Synchronous fast-exit: recognitionEnabled = false completes before any StateFlow collector sees STARTING.
                input.start(
                    settings = SpeechSettings(recognitionEnabled = false),
                    capturedAudio = capture,
                )
            },
            onInterrupted = {},
            onUnavailable = { fail(it) },
            playbackActive = { false },
            monitorFactory = { frames, ended, _ -> monitor.apply { this.frames = frames; this.ended = ended } },
        )
        try {
            duplex.start()
            monitor.frames(byteArrayOf(1, 2, 3, 4))
            monitor.trigger()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, utteranceCount)
            assertFalse("Duplex must not stay stuck in recognizing=true after fast exit", duplex.userSpeaking)

            // Because recognitionFinished() ran, a subsequent utterance is accepted cleanly.
            monitor.frames(byteArrayOf(5, 6, 7, 8))
            monitor.trigger()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, utteranceCount)
            assertFalse(duplex.userSpeaking)
        } finally {
            input.cancel()
            duplex.stop()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900))
            scope.cancel()
        }
    }

    @Test fun setMutedPausesBargeInCaptureWithoutStoppingMonitorOrPlaybackAndResumesCleanly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val group = Any()
        val monitor = Monitor()
        var utteranceCount = 0
        var interruptCount = 0
        val captureStatuses = mutableListOf<Boolean>()
        val duplex = DuplexSpeechController(
            context = app,
            scope = scope,
            audioGroup = group,
            foreground = {},
            onUtterance = { capture ->
                utteranceCount++
                capture.finish()
            },
            onInterrupted = { interruptCount++ },
            onUnavailable = { fail(it) },
            playbackActive = { true },
            monitorFactory = { frames, ended, _ -> monitor.apply { this.frames = frames; this.ended = ended } },
            onCaptureStatus = captureStatuses::add,
        )
        try {
            duplex.start()
            assertTrue(duplex.active)
            assertFalse(duplex.muted)
            assertEquals(listOf(true), captureStatuses)

            // Muting pauses barge-in without stopping the monitor or releasing duplex session.
            duplex.setMuted(true)
            assertTrue(duplex.muted)
            assertTrue(duplex.active)
            assertFalse(monitor.stopped)
            assertEquals(listOf(true, false), captureStatuses)

            monitor.frames(byteArrayOf(1, 2, 3, 4))
            monitor.trigger()
            duplex.transcript("should be ignored while muted")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, utteranceCount)
            assertEquals(0, interruptCount)

            // Unmuting restores barge-in cleanly.
            duplex.setMuted(false)
            assertFalse(duplex.muted)
            assertEquals(listOf(true, false, true), captureStatuses)
            monitor.frames(byteArrayOf(5, 6, 7, 8))
            monitor.trigger()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, utteranceCount)
        } finally {
            duplex.stop()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900))
            scope.cancel()
        }
    }
}
