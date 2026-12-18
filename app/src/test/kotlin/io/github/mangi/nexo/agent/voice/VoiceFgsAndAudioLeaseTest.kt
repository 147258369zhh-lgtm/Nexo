package io.github.mangi.nexo.agent.voice

import android.app.Application
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.IBinder
import android.os.Looper
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VoiceFgsAndAudioLeaseTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
    }

    @After
    fun tearDown() {
        while (SpeechBargeInMonitor.isCommunicationCaptureActive) {
            SpeechBargeInMonitor.leaveCommunicationMode(context)
        }
        context.getSystemService(AudioManager::class.java).mode = AudioManager.MODE_NORMAL
    }

    @Test
    fun audioLeaseDucksPlaybackOnCanDuckAndIgnoresCanDuckAndNoisyDuringRecording() {
        // 1. Playback lease ducks on CAN_DUCK, restores on GAIN, and interrupts on BECOMING_NOISY.
        var playbackInterrupted = 0
        val duckEvents = mutableListOf<Boolean>()
        val playbackLease = SpeechAudioLease(
            context = context,
            interruptOnBecomingNoisy = true,
            onDuckChanged = duckEvents::add,
        ) { playbackInterrupted++ }
        try {
            playbackLease.acquire(playback = true)
            playbackLease.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertEquals(0, playbackInterrupted)
            assertEquals(listOf(true), duckEvents)
            assertTrue(playbackLease.isDucked)

            playbackLease.handleAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            assertEquals(0, playbackInterrupted)
            assertEquals(listOf(true, false), duckEvents)
            assertFalse(playbackLease.isDucked)

            context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, playbackInterrupted)
        } finally {
            playbackLease.close()
        }

        // 2. Recording lease requests transient focus, ignores CAN_DUCK, ignores BECOMING_NOISY,
        //    and only interrupts on AUDIOFOCUS_LOSS / AUDIOFOCUS_LOSS_TRANSIENT.
        var recordingInterrupted = 0
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        val recordingLease = SpeechAudioLease(
            context = context,
            interruptOnScreenOff = false,
            interruptOnBecomingNoisy = false,
        ) { recordingInterrupted++ }
        try {
            recordingLease.acquire(playback = false, requestFocus = true)
            assertNotNull(audio.lastAudioFocusRequest)

            recordingLease.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            assertEquals(0, recordingInterrupted)

            context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, recordingInterrupted)

            recordingLease.handleAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertEquals(1, recordingInterrupted)
        } finally {
            recordingLease.close()
        }
        assertFalse(SpeechAudioLease.occupied.value)
    }

    @Test
    fun failedPreemptionDoesNotLeaveNewLeaseOccupied() {
        val previous = SpeechAudioLease(context) { error("interrupt failed") }
        val next = SpeechAudioLease(context) { error("unexpected interrupt") }
        try {
            previous.acquire(playback = false)
            val failure = assertThrows(IllegalStateException::class.java) {
                next.acquire(playback = false)
            }
            assertEquals("interrupt failed", failure.message)
            assertFalse(SpeechAudioLease.occupied.value)
        } finally {
            next.close()
            previous.close()
        }
    }

    @Test
    fun audioLeaseDispatchesCrossThreadPreemptionInterruptOnMainThread() {
        val interruptCalledOnMain = AtomicBoolean(false)
        val interruptCount = AtomicInteger(0)
        val mainLease = SpeechAudioLease(context, interruptOnBecomingNoisy = false) {
            interruptCalledOnMain.set(Looper.myLooper() == Looper.getMainLooper())
            interruptCount.incrementAndGet()
        }
        val ioLeaseRef = AtomicReference<SpeechAudioLease?>()
        try {
            mainLease.acquire(playback = false, requestFocus = true)
            val acquired = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val worker = Thread {
                try {
                    val ioLease = SpeechAudioLease(context, interruptOnScreenOff = false, interruptOnBecomingNoisy = false) {}
                    ioLeaseRef.set(ioLease)
                    ioLease.acquire(playback = false, requestFocus = true)
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    acquired.countDown()
                }
            }
            worker.start()
            assertTrue(acquired.await(3, TimeUnit.SECONDS))
            assertEquals(null, failure.get())
            // Must NOT have executed mainLease.interrupt() synchronously on the IO thread!
            assertEquals(0, interruptCount.get())

            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, interruptCount.get())
            assertTrue(interruptCalledOnMain.get())
        } finally {
            ioLeaseRef.get()?.close()
            mainLease.close()
        }
        assertFalse(SpeechAudioLease.occupied.value)
    }

    @Test
    fun assistantSpeechForegroundSetsFlagsOnlyAfterPromoteAndPreservesActiveDuplex() {
        val controller = Robolectric.buildService(RecordingTestService::class.java).create()
        val service = controller.get()
        try {
            var rejectStart = false
            var stopForegroundCalls = 0
            val fg = AssistantSpeechForeground(
                service = service,
                startForegroundAction = { _, _, _ ->
                    if (rejectStart) throw SecurityException("FGS start denied")
                },
                stopForegroundAction = { stopForegroundCalls++ },
            )

            // Failed promote() must not leave recordingActive / monitoring / playback stuck true.
            rejectStart = true
            assertThrows(SpeechFailure::class.java) { fg.recording() }
            assertFalse(fg.isRecordingActive)
            assertThrows(SpeechFailure::class.java) { fg.monitoring() }
            assertFalse(fg.isMonitoringActive)
            assertThrows(SpeechFailure::class.java) { fg.playback() }
            assertFalse(fg.isPlaybackActive)

            // Succeeding promote() sets flags cleanly and delayed demote is cancelled by new monitoring.
            rejectStart = false
            fg.monitoring()
            assertTrue(fg.isMonitoringActive)
            fg.playback()
            assertTrue(fg.isPlaybackActive)
            fg.playbackStopped()
            assertFalse(fg.isPlaybackActive)
            assertTrue(fg.isMonitoringActive)
            assertEquals(0, stopForegroundCalls)

            // Stopping monitoring schedules delayed demote; re-entering recording cancels demote.
            fg.monitoringStopped()
            fg.recording()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertTrue(fg.isRecordingActive)
            assertEquals(0, stopForegroundCalls)

            fg.recordingStopped()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertEquals(1, stopForegroundCalls)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun duplexCommunicationModeSetsVoiceCommunicationUsageAndRestoresNormalMode() {
        val manager = context.getSystemService(AudioManager::class.java)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
        assertFalse(SpeechBargeInMonitor.isCommunicationCaptureActive)
        SpeechPcmOutput().use { defaultOutput ->
            assertEquals(AudioAttributes.USAGE_ASSISTANT, defaultOutput.audioUsage)
        }

        SpeechBargeInMonitor.enterCommunicationMode(context)
        try {
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, manager.mode)
            assertTrue(SpeechBargeInMonitor.isCommunicationCaptureActive)
            SpeechPcmOutput().use { duplexOutput ->
                assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, duplexOutput.audioUsage)
            }
        } finally {
            SpeechBargeInMonitor.leaveCommunicationMode(context)
        }

        assertFalse(SpeechBargeInMonitor.isCommunicationCaptureActive)
        assertEquals(AudioManager.MODE_NORMAL, manager.mode)
    }

    internal class RecordingTestService : Service() {
        override fun onBind(intent: Intent?): IBinder? = null
    }
}
