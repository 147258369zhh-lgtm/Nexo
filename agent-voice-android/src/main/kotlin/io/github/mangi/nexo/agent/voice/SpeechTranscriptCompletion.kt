package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Keep the raw transcript on non-cancellation failure, for both composer inputs. */
suspend fun finishSpeechTranscript(
    text: String, enabled: Boolean, refine: suspend (String) -> String,
): String {
    currentCoroutineContext().ensureActive()
    if (!enabled) return text
    return try {
        refine(text).also { currentCoroutineContext().ensureActive() }.ifBlank { text }
    } catch (error: Exception) {
        // A locally timed-out refinement may fall back, but an expired/cancelled caller must not send.
        currentCoroutineContext().ensureActive()
        if (error is io.github.zhh_lgtm.nexo.run.RunStopSignal || error is InterruptedException) throw error
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        AndroidAgentLogger.warn("Nexo speech refine skipped: code=${error.speechFailure().code} type=${error.javaClass.simpleName}")
        text
    }
}
