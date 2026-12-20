package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.pcmToWav
import android.content.Context
import io.github.mangi.nexo.agent.voice.SpeechRecognitionProfile
import io.github.mangi.nexo.agent.voice.SpeechTranscriptRefiner
import io.github.mangi.nexo.agent.voice.finishSpeechTranscript
import io.github.mangi.nexo.agent.voice.loadSpeechRecognitionProfile
import io.github.mangi.nexo.agent.voice.*
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.zhh_lgtm.nexo.voice.SpeechCaptureFormat
import io.github.mangi.nexo.data.model.supportsLiveRecognition
import io.github.mangi.nexo.data.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal suspend fun transcribeComposerSpeech(context: Context, pcm: ByteArray): String = withContext(Dispatchers.IO) {
    require(pcm.isNotEmpty() && pcm.size % 2 == 0 && pcm.size <= SpeechRecorder.MAX_BYTES) { "没有可转写的录音" }
    val profile = loadSpeechRecognitionProfile(context, SpeechSettingsRepository.settings())
    val raw = withTimeout(95_000) { transcribeComposerPcm(context, pcm, profile) }
    finishSpeechTranscript(raw, profile.settings.refineTranscript) { SpeechTranscriptRefiner(context).refine(it) }
}

private suspend fun transcribeComposerPcm(context: Context, pcm: ByteArray,
    profile: SpeechRecognitionProfile,
): String {
    val settings = profile.settings
    val secrets = profile.credentials
    val result = when {
        settings.asr == AsrProvider.LOCAL -> LocalSpeechRuntime.transcribe(settings, pcm)
        settings.asr.supportsLiveRecognition() -> coroutineScope {
            val frames = Channel<ByteArray>(2)
            val producer = launch {
                try { for (offset in pcm.indices step SpeechCaptureFormat.FRAME_BYTES) {
                    val frame = pcm.copyOfRange(offset, minOf(offset + SpeechCaptureFormat.FRAME_BYTES, pcm.size))
                    frames.send(frame); delay(frame.size * 1000L / (SpeechRecorder.RATE * 2))
                } } finally { frames.close() }
            }
            try { recognizeSpeechStream(settings, secrets, frames, {}, {}, {}, 0) }
            finally { producer.cancel(); frames.cancel() }
        }
        else -> recognizeSpeechFile(context, settings, secrets, pcmToWav(pcm)) {}
    }
    require(result.isNotBlank()) { "没有识别到语音" }
    return result
}
