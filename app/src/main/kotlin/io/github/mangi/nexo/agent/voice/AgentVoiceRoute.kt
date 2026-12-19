package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Agent export uses the selected speech route, not the chat model or cloud_media routing. */
internal object AgentVoiceRoute {
    class Resolved(val settings: SpeechSettings, val credentials: SpeechCredentials)

    // Keep these suspend lambda bodies out of generated default-argument stubs (Kotlin IR).
    private val readSettings: suspend () -> SpeechSettings = { SpeechSettingsRepository.settings() }
    private val readCredentials: suspend (Context) -> SpeechCredentials = { context ->
        SpeechSettingsRepository.credentials(context)
    }

    // Read-only preflight: no synthesis, remote probes, settings writes, or permission requests.
    fun isAvailable(context: Context): Boolean =
        runBlocking(Dispatchers.IO + RuntimeInvocationScope.coroutineContext()) { load(context) != null }

    suspend fun load(
        context: Context,
        settingsProvider: (suspend () -> SpeechSettings)? = null,
        credentialsProvider: (suspend (Context) -> SpeechCredentials)? = null,
    ): Resolved? = try {
        val settings = (settingsProvider ?: readSettings)()
        if (settings.tts == TtsProvider.NONE) null else {
            val credentials = if (settings.tts == TtsProvider.LOCAL) SpeechCredentials() else {
                val stored = (credentialsProvider ?: readCredentials)(context)
                SpeechCredentialPolicy.resolve(context, settings, stored, synthesis = true)
            }
            validateSpeechSettings(settings, credentials, synthesis = true)
            Resolved(settings, credentials)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cancelled: io.github.mangi.nexo.agent.runtime.AgentRunCancelledException) {
        throw cancelled
    } catch (_: Exception) {
        // Missing, unreadable or incompatible credentials/settings must not trigger provider fallback.
        null
    }
}
