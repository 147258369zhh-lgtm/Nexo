package io.github.mangi.nexo.agent.voice

import android.content.Context
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository

internal fun appSpeechSettingsEditor(context: Context) = SpeechSettingsEditor(
    loadSettings = SpeechSettingsRepository::settings,
    loadCredentials = { SpeechSettingsRepository.credentials(context) },
    updateCredentials = { changes -> SpeechSettingsRepository.updateCredentials(context, changes) },
    saveSettings = SpeechSettingsRepository::save,
    resolver = SpeechCredentialPolicy,
    resolveCredentials = { settings, stored, synthesis ->
        SpeechCredentialPolicy.resolve(context, settings, stored, synthesis)
    },
    checkRecognitionProfile = { settings -> loadSpeechRecognitionProfile(context, settings) },
)
