package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.speechCaptureLevel
import io.github.zhh_lgtm.nexo.voice.timeDomainWaveform
import io.github.zhh_lgtm.nexo.voice.SpeechAudioCapture
import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import io.github.zhh_lgtm.nexo.voice.speechFrameChannel
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class SpeechRecorder private constructor(private val liveRate: Int?) : SpeechAudioCapture {
    constructor() : this(null)

    override val frames = if (liveRate == null) speechFrameChannel() else Channel<ByteArray>(8)
    private val finishing = AtomicBoolean(false)
    @Volatile private var recorder: AudioRecord? = null

    override suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit) =
        record(onReady, onLevel) {}

    override suspend fun record(
        onReady: () -> Unit,
        onLevel: (Float) -> Unit,
        onWaveform: (FloatArray) -> Unit,
    ) = withContext(Dispatchers.IO) {
        try {
            if (finishing.get()) return@withContext
            SpeechBargeInMonitor.awaitCaptureReleased()
            if (finishing.get()) return@withContext
            val rate = liveRate ?: RATE
            // Full-duplex audio is streamed in 40 ms chunks and never accumulated into a recording.
            val frameBytes = if (liveRate == null) FRAME_BYTES else rate * 2 / 25
            val source = if (liveRate == null) MediaRecorder.AudioSource.VOICE_RECOGNITION
                else MediaRecorder.AudioSource.VOICE_COMMUNICATION
            val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minimum <= 0) throw SpeechFailure(SpeechErrorCode.AUDIO, "设备不支持语音录音格式")
            val audio = try {
                AudioRecord(source, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, frameBytes * 2))
            } catch (_: IllegalArgumentException) {
                throw SpeechFailure(SpeechErrorCode.AUDIO, "无法初始化麦克风")
            }
            recorder = audio
            if (audio.state != AudioRecord.STATE_INITIALIZED) throw SpeechFailure(SpeechErrorCode.AUDIO, "无法初始化麦克风")
            if (finishing.get()) return@withContext
            try {
                audio.startRecording()
            } catch (_: IllegalStateException) {
                if (finishing.get()) return@withContext
                throw SpeechFailure(SpeechErrorCode.AUDIO, "麦克风不可用，可能正被其他应用占用")
            }
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw SpeechFailure(SpeechErrorCode.AUDIO, "麦克风不可用，可能正被其他应用占用")
            }
            onReady()
            var total = 0
            while (!finishing.get() && (liveRate != null || total < MAX_BYTES)) {
                ensureActive()
                val frame = ByteArray(if (liveRate == null) minOf(frameBytes, MAX_BYTES - total) else frameBytes)
                val count = audio.read(frame, 0, frame.size)
                if (count <= 0 && finishing.get()) break
                if (count <= 0 || count % 2 != 0) throw SpeechFailure(SpeechErrorCode.AUDIO, "麦克风读取失败")
                val bytes = if (count == frame.size) frame else frame.copyOf(count)
                val sent = frames.trySend(bytes)
                if (sent.isFailure) {
                    if (finishing.get() && sent.isClosed) break
                    throw SpeechFailure(SpeechErrorCode.BACKPRESSURE, "网络上传不及时，请重试")
                }
                if (liveRate == null) {
                    total += count
                    onLevel(speechCaptureLevel(bytes))
                    onWaveform(timeDomainWaveform(bytes))
                }
            }
        } catch (denied: SecurityException) {
            throw denied.speechFailure()
        } finally {
            finishing.set(true)
            val audio = recorder
            recorder = null
            try {
                audio?.release()
            } finally {
                frames.close()
            }
        }
    }

    override fun finish() {
        finishing.set(true)
        // stop 解除阻塞 read；由录音协程在 finally 中唯一释放实例。
        try {
            recorder?.stop()
        } catch (_: IllegalStateException) {
            // Not initialized or already stopped.
        } catch (_: SecurityException) {
            // Permission was revoked; the recording coroutine still owns release.
        }
    }

    override fun cancel() { finish(); frames.cancel() }

    companion object {
        internal fun live(rate: Int) = SpeechRecorder(rate)

        const val RATE = SpeechCaptureFormat.RATE
        const val FRAME_BYTES = SpeechCaptureFormat.FRAME_BYTES
        const val MAX_BYTES = SpeechCaptureFormat.MAX_BYTES
    }
}
