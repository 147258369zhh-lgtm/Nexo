package io.github.mangi.nexo.agent.workflow

import android.app.Application
import android.media.AudioRecord
import androidx.room.Room
import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [PosixAtomicFileRename::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NotebookRecordingCaptureTest {
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private lateinit var db: NotebookTestDatabase
    private lateinit var store: NotebookStore
    private val control = NotebookCaptureControl()
    private val saved = mutableListOf<String>()
    private var state = NotebookRecordingState(NotebookRecordingPhase.STARTING, sessionId = "session")

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(app, NotebookTestDatabase::class.java).build()
        store = object : NotebookStore(app, db, db.notebook(), System::currentTimeMillis) {
            override suspend fun <T> withBackupLock(block: suspend () -> T) = block()
            override suspend fun meetingOrigin(room: String, text: String): Boolean? = error("Unexpected meeting")
            override suspend fun onSaved(id: String) { saved += id }
        }
    }

    @After fun close() {
        ShadowAudioRecord.clearSource()
        db.close()
    }

    @Test fun pauseCheckpointsAndReleasesMicThenInterruptionSavesBothSegmentsOnce() = runBlocking {
        val files = NotebookRecordingFiles(app)
        val frame = ByteArray(SpeechCaptureFormat.FRAME_BYTES) { it.toByte() }
        val mics = mutableListOf<AudioRecord>()
        ShadowAudioRecord.setSourceProvider { mic ->
            mics += mic
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(data: ByteArray, offset: Int, size: Int, blocking: Boolean): Int {
                    assertFalse(blocking)
                    assertEquals(frame.size, size)
                    frame.copyInto(data, offset)
                    control.request(if (mics.size == 1) NotebookCaptureCommand.PAUSE else NotebookCaptureCommand.INTERRUPTED)
                    return frame.size
                }
            }
        }
        val events = mutableListOf<String>()
        NotebookRecordingCapture(app, control, { store }, withAudioLease = { capture ->
            events += "acquire"
            try { capture() } finally { events += "close" }
        }) { transform ->
            state = transform(state)
            if (state.phase == NotebookRecordingPhase.PAUSED) {
                assertEquals(AudioRecord.STATE_UNINITIALIZED, mics.single().state)
                val file = store.attachment(files.protectedAudioNames().single())
                RandomAccessFile(file, "r").use {
                    assertEquals(frame.size.toLong(), notebookRecordingPcmSize(it, requireCheckpoint = true))
                }
                events += "pause"
                control.request(NotebookCaptureCommand.RECORD)
            }
            if (state.phase == NotebookRecordingPhase.SAVING) events += "saving"
        }.record(null, null)

        assertEquals(listOf("acquire", "pause", "close", "saving"), events)
        assertEquals(2, mics.distinct().size)
        assertTrue(mics.all { it.state == AudioRecord.STATE_UNINITIALIZED })
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertEquals(NotebookRecordingPhase.SAVED, state.phase)
        assertEquals("录音已中断，已保存录到的内容", state.message)
        assertEquals(400L, state.durationMs)
        assertEquals(0f, state.level, 0f)
        val id = requireNotNull(state.noteId)
        assertEquals(listOf(id), saved)
        val note = requireNotNull(store.read(id))
        assertArrayEquals(frame + frame, notepadWavPcm(store.attachment(note.attachments.single()).readBytes()))
        assertTrue(files.protectedAudioNames().isEmpty())
    }

    @Test fun discardBeforeCaptureSkipsLeaseAndRemovesJournal() = runBlocking {
        control.request(NotebookCaptureCommand.DISCARD)
        NotebookRecordingCapture(app, control, { store }, withAudioLease = { error("Unexpected lease") }) {
            state = it(state)
        }.record("note", null)

        assertEquals(NotebookRecordingState(sessionId = "session"), state)
        assertTrue(saved.isEmpty())
        assertTrue(NotebookRecordingFiles(app).protectedAudioNames().isEmpty())
    }
}
