package io.github.mangi.nexo.agent.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.Closeable
import kotlinx.coroutines.CancellationException

interface SpeechAudioOutput : Closeable {
    fun write(bytes: ByteArray)
    fun finish()
    fun drained(): Boolean
    /** 音频焦点要求降音时衰减音量；实现可以忽略。 */
    fun setDucked(ducked: Boolean) {}
    /** 收尾前把音量线性降到 0；实现可以忽略。 */
    fun fadeOut(durationMs: Int) {}
}

class SpeechPcmOutput(
    voiceCommunication: Boolean = SpeechBargeInMonitor.isCommunicationCaptureActive,
) : SpeechAudioOutput {
    internal val audioUsage: Int = if (voiceCommunication) {
        AudioAttributes.USAGE_VOICE_COMMUNICATION
    } else {
        AudioAttributes.USAGE_ASSISTANT
    }
    private var track: AudioTrack? = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(audioUsage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes(maxOf(SAMPLE_RATE, AudioTrack.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)))
        .setTransferMode(AudioTrack.MODE_STREAM).build()
    private val playbackChanged = java.lang.Object()
    private var frames = 0L
    private var started = false
    private var finished = false
    private var ducked = false
    private var fading = false

    override fun write(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val written = synchronized(this) {
                val audio = track ?: throw CancellationException("Speech playback stopped")
                check(!finished) { "Speech audio input already finished" }
                val remaining = bytes.size - offset
                val count = audio.write(bytes, offset, remaining, AudioTrack.WRITE_NON_BLOCKING)
                if (count < 0) throw SpeechFailure(SpeechErrorCode.AUDIO, "音频播放失败")
                frames += count / BYTES_PER_FRAME
                // 空音轨提前启动会在等待云端首包时超时停用；写满后再启动，短写也表示已达到可写上限。
                if (!started && frames > 0 && (frames >= audio.bufferSizeInFrames || count < remaining)) {
                    audio.play()
                    started = true
                }
                count
            }
            offset += written
            if (written == 0) {
                synchronized(playbackChanged) {
                    synchronized(this) {
                        if (track == null) throw CancellationException("Speech playback stopped")
                    }
                    playbackChanged.wait(5L)
                }
            }
        }
    }

    @Synchronized override fun finish() {
        val audio = track ?: throw CancellationException("Speech playback stopped")
        if (finished) return
        // 短音频可能永远填不满启动阈值，结束输入时按实际帧数启动，不补静音或截掉正文。
        if (!started && frames > 0) {
            audio.setStartThresholdInFrames(frames.toInt())
            audio.play()
            started = true
        }
        finished = true
    }

    @Synchronized override fun drained(): Boolean = track?.let {
        finished && (it.playbackHeadPosition.toLong() and 0xffffffffL) >= frames
    } ?: true

    @Synchronized override fun setDucked(ducked: Boolean) {
        this.ducked = ducked
        if (!fading) {
            track?.setVolume(if (ducked) DUCK_VOLUME else 1f)
        }
    }

    /**
     * 打断用的音量斜坡。AudioTrack 的音量按缓冲区生效，线性收 8 档就足够听不出台阶；
     * 方法会在调用线程上停留 [durationMs]，调用方负责放到 IO 线程。
     */
    override fun fadeOut(durationMs: Int) {
        val initialGain = synchronized(this) {
            if (!started || finished || track == null) return
            fading = true
            if (ducked) DUCK_VOLUME else 1f
        }
        val total = durationMs.coerceIn(MIN_FADE_MS, MAX_FADE_MS)
        val stepMs = (total / FADE_STEPS).coerceAtLeast(1)
        for (step in FADE_STEPS - 1 downTo 0) {
            setVolume(initialGain * (step / FADE_STEPS.toFloat()))
            val deadline = System.nanoTime() + stepMs * 1_000_000L
            synchronized(playbackChanged) {
                while (true) {
                    synchronized(this) {
                        if (track == null) return
                    }
                    val remainingNanos = deadline - System.nanoTime()
                    if (remainingNanos <= 0) break
                    val millis = remainingNanos / 1_000_000L
                    val nanos = (remainingNanos % 1_000_000L).toInt()
                    playbackChanged.wait(millis, nanos)
                }
            }
        }
        setVolume(0f)
    }

    @Synchronized private fun setVolume(volume: Float) {
        track?.setVolume(volume.coerceIn(0f, 1f))
    }

    override fun close() {
        synchronized(playbackChanged) {
            try {
                synchronized(this) {
                    val audio = track ?: return
                    track = null
                    var failure: Throwable? = null
                    fun attempt(action: () -> Unit) {
                        try { action() } catch (error: Throwable) {
                            if (failure == null) failure = error else failure?.addSuppressed(error)
                        }
                    }
                    attempt { audio.pause() }
                    attempt { audio.flush() }
                    attempt { audio.release() }
                    failure?.let { throw it }
                }
            } finally {
                playbackChanged.notifyAll()
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 24_000
        const val BYTES_PER_FRAME = 2
        const val FADE_STEPS = 8
        const val MIN_FADE_MS = 40
        const val MAX_FADE_MS = 400
        const val DUCK_VOLUME = 0.25f
    }
}
