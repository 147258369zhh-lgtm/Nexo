package io.github.mangi.nexo.agent.voice

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Looper
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VoiceFgsAndAudioLeaseTest {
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

    internal class RecordingTestService : Service() {
        override fun onBind(intent: Intent?): IBinder? = null
    }
}
