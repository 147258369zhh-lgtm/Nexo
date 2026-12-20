package io.github.mangi.nexo.agent.workflow

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** One foreground recording. The host checks permissions and scopes updates and audio focus to this session. */
class NotebookRecordingCapture(
    private val context: Context,
    private val control: NotebookCaptureControl,
    private val openStore: () -> NotebookStore,
    private val withAudioLease: suspend (suspend () -> Unit) -> Unit,
    private val update: ((NotebookRecordingState) -> NotebookRecordingState) -> Unit,
) {
    suspend fun record(noteId: String?, folderId: String?) {
        var files: NotebookRecordingFiles? = null
        var draft: NotebookRecordingDraft? = null
        var wake: PowerManager.WakeLock? = null
        try {
            val repository = withContext(Dispatchers.IO) { openStore() }
            repository.initialize()
            val storage = withContext(Dispatchers.IO) { NotebookRecordingFiles(context.applicationContext) }
            files = storage
            val current = withContext(Dispatchers.IO) { storage.create(noteId, folderId, activate = true) }
            draft = current
            var interrupted = false
            if (!control.current.terminal) {
                wake = context.getSystemService(PowerManager::class.java).newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "${context.packageName}:notebook-recording",
                ).apply { acquire(65 * 60_000L) }
                try {
                    withContext(Dispatchers.IO) {
                        withAudioLease { capture(storage, current) }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException && !currentCoroutineContext().isActive) throw error
                    Log.w("NotebookRecording", "Capture stopped: ${error.javaClass.simpleName}")
                    interrupted = true
                }
            }
            if (control.current == NotebookCaptureCommand.INTERRUPTED) interrupted = true
            finish(repository, storage, current, interrupted)
        } catch (error: Exception) {
            Log.w("NotebookRecording", "Could not finish recording: ${error.javaClass.simpleName}")
            update { it.copy(phase = NotebookRecordingPhase.ERROR, level = 0f,
                message = if (draft == null) "录音未能开始，请重试" else "录音文件已保留，下次打开记事本时会尝试恢复") }
        } finally {
            draft?.let { files?.deactivate(it) }
            runCatching { wake?.let { if (it.isHeld) it.release() } }
        }
    }

    private suspend fun finish(
        repository: NotebookStore,
        storage: NotebookRecordingFiles,
        draft: NotebookRecordingDraft,
        interrupted: Boolean,
    ) {
        val discard = control.current == NotebookCaptureCommand.DISCARD
        update { it.copy(phase = NotebookRecordingPhase.SAVING, level = 0f) }
        val saved = withContext(NonCancellable + Dispatchers.IO) {
            if (discard) {
                storage.discard(draft)
                null
            } else repository.completeRecording(draft)
        }
        update { previous ->
            when {
                discard -> NotebookRecordingState(sessionId = previous.sessionId)
                saved == null -> previous.copy(phase = NotebookRecordingPhase.ERROR, message = "没有录到有效内容，请重新录音")
                else -> previous.copy(
                    phase = NotebookRecordingPhase.SAVED, noteId = saved.id,
                    message = if (interrupted) "录音已中断，已保存录到的内容" else null,
                )
            }
        }
    }

    private suspend fun capture(files: NotebookRecordingFiles, draft: NotebookRecordingDraft) {
        val minimum = AudioRecord.getMinBufferSize(
            SpeechCaptureFormat.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minimum > 0) { "设备不支持录音格式" }
        val frame = ByteArray(SpeechCaptureFormat.FRAME_BYTES)
        NotebookWavWriter(files.audio(draft)).use { writer ->
            while (!control.current.terminal && writer.bytes < NOTEBOOK_MAX_PCM_BYTES) {
                if (control.current == NotebookCaptureCommand.PAUSE) {
                    publish(NotebookRecordingPhase.PAUSED, writer.bytes)
                    control.awaitResumeOrFinish()
                    continue
                }
                recordSegment(writer, frame, maxOf(minimum * 2, frame.size * 2))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun recordSegment(writer: NotebookWavWriter, frame: ByteArray, bufferSize: Int) {
        val mic = AudioRecord(
            MediaRecorder.AudioSource.MIC, SpeechCaptureFormat.RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, bufferSize,
        )
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            if (control.current != NotebookCaptureCommand.RECORD) return
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            publish(NotebookRecordingPhase.RECORDING, writer.bytes)
            readFrames(mic, writer, frame)
        } finally {
            // All AudioRecord calls happen in this coroutine, including pause and release.
            runCatching { mic.stop() }
            mic.release()
            writer.checkpoint()
            update { it.copy(durationMs = duration(writer.bytes), level = 0f) }
        }
    }

    private suspend fun readFrames(mic: AudioRecord, writer: NotebookWavWriter, frame: ByteArray) {
        var lastRead = SystemClock.elapsedRealtime()
        var checkpoint = lastRead
        var lastLevel = lastRead
        while (control.current == NotebookCaptureCommand.RECORD && writer.bytes < NOTEBOOK_MAX_PCM_BYTES) {
            val size = minOf(frame.size.toLong(), NOTEBOOK_MAX_PCM_BYTES - writer.bytes).toInt()
            val count = mic.read(frame, 0, size, AudioRecord.READ_NON_BLOCKING)
            val now = SystemClock.elapsedRealtime()
            if (count == 0) {
                check(now - lastRead < 3500) { "麦克风没有返回录音数据" }
                delay(30)
                continue
            }
            check(count > 0 && count % 2 == 0) { "麦克风读取中断" }
            writer.append(frame, count)
            lastRead = now
            if (now - checkpoint >= 1000) {
                writer.checkpoint()
                checkpoint = now
                check(mic.activeRecordingConfiguration?.isClientSilenced != true) { "录音被系统暂停" }
            }
            if (now - lastLevel >= 350) {
                publish(NotebookRecordingPhase.RECORDING, writer.bytes, level(frame, count))
                lastLevel = now
            }
        }
    }

    private fun level(frame: ByteArray, count: Int): Float {
        var energy = 0.0
        for (i in 0 until count step 2) {
            val sample = ((frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)).toShort().toDouble()
            energy += sample * sample
        }
        return (sqrt(energy / (count / 2)) / 4000).toFloat().coerceIn(0f, 1f)
    }

    private fun duration(bytes: Long) = bytes * 1000 / (SpeechCaptureFormat.RATE * 2)

    private fun publish(phase: NotebookRecordingPhase, bytes: Long, level: Float = 0f) {
        update { it.copy(phase = phase, durationMs = duration(bytes), level = level) }
    }
}
