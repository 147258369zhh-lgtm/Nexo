package io.github.zhh_lgtm.nexo.voice

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

fun speechCaptureLevel(bytes: ByteArray): Float {
    if (bytes.size < 2) return 0f
    require(bytes.size % 2 == 0)
    var energy = 0.0
    for (index in bytes.indices step 2) {
        val sample = ((bytes[index].toInt() and 255) or (bytes[index + 1].toInt() shl 8)).toShort().toDouble()
        energy += sample * sample
    }
    return (sqrt(energy / (bytes.size / 2)) / 4000).toFloat().coerceIn(0f, 1f)
}

/** A fixed-size, time-domain snapshot for the voice orb; no audio history leaves this callback. */
fun timeDomainWaveform(bytes: ByteArray): FloatArray {
    val targetSamples = 128
    val samples = bytes.size / 2
    if (samples <= 0) return FloatArray(targetSamples)
    return FloatArray(targetSamples) { slot ->
        val start = slot * samples / targetSamples
        val end = ((slot + 1) * samples / targetSamples).coerceAtLeast(start + 1)
        var peak = 0
        for (sampleIndex in start until minOf(end, samples)) {
            val byteIndex = sampleIndex * 2
            val sample = ((bytes[byteIndex].toInt() and 255) or (bytes[byteIndex + 1].toInt() shl 8)).toShort().toInt()
            if (kotlin.math.abs(sample) > kotlin.math.abs(peak)) peak = sample
        }
        (peak / 32768f).coerceIn(-1f, 1f)
    }
}

fun pcmToWav(pcm: ByteArray, sampleRate: Int = SpeechCaptureFormat.RATE): ByteArray =
    pcmWavHeader(pcm.size, sampleRate) + pcm

fun pcmWavHeader(byteCount: Int, sampleRate: Int): ByteArray {
    require(sampleRate in 1..Int.MAX_VALUE / 2) { "Sample rate must be positive" }
    require(byteCount in 0..Int.MAX_VALUE - 44)
    return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + byteCount); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(1); putInt(sampleRate)
        putInt(sampleRate * 2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(byteCount)
    }.array()
}

suspend fun collectSpeechAudio(frames: kotlinx.coroutines.channels.ReceiveChannel<ByteArray>): ByteArray {
    val pcm = collectSpeechPcm(frames)
    return pcmToWav(pcm)
}

/** 本地语音适配器直接消费 16 kHz、16-bit、单声道 PCM。 */
suspend fun collectSpeechPcm(
    frames: kotlinx.coroutines.channels.ReceiveChannel<ByteArray>,
): ByteArray {
    val out = ByteArrayOutputStream()
    for (frame in frames) {
        if (frame.size > SpeechCaptureFormat.MAX_BYTES - out.size()) {
            throw SpeechFailure(SpeechErrorCode.AUDIO, "录音超过长度限制")
        }
        out.write(frame)
    }
    if (out.size() == 0) throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "没有录到语音，请重试")
    return out.toByteArray()
}
