package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository

internal val AgentVoiceRoute = AgentVoiceRouteResolver(
    readSettings = { SpeechSettingsRepository.settings() },
    readCredentials = { context -> SpeechSettingsRepository.credentials(context) },
    resolveCredentials = { context, settings, stored ->
        SpeechCredentialPolicy.resolve(context, settings, stored, synthesis = true)
    },
    invocationContext = { RuntimeInvocationScope.coroutineContext() },
)
