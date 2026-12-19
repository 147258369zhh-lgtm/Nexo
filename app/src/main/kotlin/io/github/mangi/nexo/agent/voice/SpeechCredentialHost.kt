package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ProviderRepository

internal object SpeechCredentialPolicy : SpeechCredentialResolver(ProviderRepository::allProviders) {
    suspend fun resolve(
        context: Context, settings: SpeechSettings, stored: SpeechCredentials, synthesis: Boolean,
    ): SpeechCredentials = resolve(settings, stored, synthesis, cloud = {
        CloudToolsSettingsRepository.settings() to CloudToolsSettingsRepository.credentials(context)
    })
}
