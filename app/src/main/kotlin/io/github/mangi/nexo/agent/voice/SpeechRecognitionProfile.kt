package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository

internal class SpeechRecognitionProfile(val settings: SpeechSettings, val credentials: SpeechCredentials)

internal suspend fun loadSpeechRecognitionProfile(
    context: Context, settings: SpeechSettings, credentials: SpeechCredentials? = null,
    requireEnabled: Boolean = true,
): SpeechRecognitionProfile {
    if (requireEnabled && !settings.recognitionEnabled) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "说话转文字未启用")
    val resolved = SpeechCredentialPolicy.resolve(context, settings, credentials ?: SpeechSettingsRepository.credentials(context), synthesis = false)
    validateSpeechSettings(settings.copy(recognitionEnabled = true), resolved, synthesis = false)
    return SpeechRecognitionProfile(settings, resolved)
}
