package io.github.zhh_lgtm.nexo.voice

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

object SpeechCaptureFormat {
    const val RATE = 16_000
    const val FRAME_BYTES = 6_400
    const val MAX_BYTES = RATE * 2 * 60
}

interface SpeechAudioCapture {
    val frames: ReceiveChannel<ByteArray>
    suspend fun record(onReady: () -> Unit, onLevel: (Float) -> Unit)
    /** Optional source-compatible callback for the visual orb; existing capture doubles stay unchanged. */
    suspend fun record(
        onReady: () -> Unit,
        onLevel: (Float) -> Unit,
        onWaveform: (FloatArray) -> Unit,
    ) = record(onReady, onLevel)
    fun finish()
    fun cancel()
}

/** PCM is memory-bounded by [SpeechCaptureFormat.MAX_BYTES], so inference latency must not drop frames. */
fun speechFrameChannel(): Channel<ByteArray> = Channel(Channel.UNLIMITED)
