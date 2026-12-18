package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.voice.collectSpeechPcm
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope

/** Records locally first. The chosen destination is the only consumer of the captured samples. */
internal class ComposerVoiceCapture(context: Context) {
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + owner)
    private val recorder = SpeechRecorder()
    private val mutableLevel = MutableStateFlow(0f)
    val level = mutableLevel.asStateFlow()
    private val interrupted = AtomicBoolean(false)
    private val capture = scope.async(start = CoroutineStart.LAZY) {
        try {
            val lease = SpeechAudioLease(
                context = context,
                interruptOnBecomingNoisy = false,
            ) { interrupted.set(true); recorder.cancel() }
            try {
                lease.acquire(playback = false, requestFocus = true)
                Result.success(coroutineScope {
                    val pcm = async { collectSpeechPcm(recorder.frames) }
                    recorder.record({}, { mutableLevel.value = it })
                    pcm.await()
                })
            } finally {
                lease.close()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        } finally {
            recorder.cancel()
            mutableLevel.value = 0f
        }
    }

    init {
        capture.invokeOnCompletion { owner.complete() }
        capture.start()
    }

    fun stop() = recorder.finish()

    suspend fun finish(): ByteArray {
        stop()
        return withTimeout(5_000) {
            val pcm = capture.await().getOrThrow()
            check(!interrupted.get()) { "录音已中断" }
            pcm
        }
    }

    fun cancel() {
        capture.cancel()
        recorder.cancel()
    }
}
