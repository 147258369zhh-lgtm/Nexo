package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Agent export uses the selected speech route, not the chat model or cloud_media routing. */
class AgentVoiceRouteResolver(
    private val readSettings: suspend () -> SpeechSettings,
    private val readCredentials: suspend (Context) -> SpeechCredentials,
    private val resolveCredentials: suspend (Context, SpeechSettings, SpeechCredentials) -> SpeechCredentials,
    private val invocationContext: () -> CoroutineContext,
) {
    class Resolved internal constructor(val settings: SpeechSettings, val credentials: SpeechCredentials)

    // Read-only preflight: no synthesis, remote probes, settings writes, or permission requests.
    fun isAvailable(context: Context): Boolean =
        runBlocking(Dispatchers.IO + invocationContext()) { load(context) != null }

    suspend fun load(
        context: Context,
        settingsProvider: (suspend () -> SpeechSettings)? = null,
        credentialsProvider: (suspend (Context) -> SpeechCredentials)? = null,
    ): Resolved? = try {
        val settings = (settingsProvider ?: readSettings)()
        if (settings.tts == TtsProvider.NONE) null else {
            val credentials = if (settings.tts == TtsProvider.LOCAL) SpeechCredentials() else {
                val stored = (credentialsProvider ?: readCredentials)(context)
                resolveCredentials(context, settings, stored)
            }
            validateSpeechSettings(settings, credentials, synthesis = true)
            Resolved(settings, credentials)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cancelled: AgentRunCancelledException) {
        throw cancelled
    } catch (_: Exception) {
        // Missing, unreadable or incompatible credentials/settings must not trigger provider fallback.
        null
    }
}
