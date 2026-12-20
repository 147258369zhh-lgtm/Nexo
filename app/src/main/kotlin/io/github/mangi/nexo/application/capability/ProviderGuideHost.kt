package io.github.mangi.nexo.application.capability

import io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository

internal val providerGuide by lazy {
    ProviderGuide(
        speech = SpeechChoices(SpeechCredentialPolicy),
        readSpeech = { SpeechSettingsRepository.credentials(it) },
        readCloud = { CloudToolsSettingsRepository.credentials(it) },
        loadOverrides = RelayCapabilityOverrideStore::loadAll,
        account = ProviderCredentialRepository::account,
    )
}
