package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.SpeechConnectionSource
import io.github.mangi.nexo.data.model.SpeechCredentialField
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One editor per settings page. Draft credentials are confined to the owning page's coroutine context. */
class SpeechSettingsEditor(
    val loadSettings: suspend () -> SpeechSettings,
    val loadCredentials: suspend () -> SpeechCredentials,
    private val updateCredentials: suspend (Map<SpeechCredentialField, String>) -> Unit,
    private val saveSettings: suspend (SpeechSettings) -> Unit,
    private val resolver: SpeechCredentialResolver,
    private val resolveCredentials: suspend (SpeechSettings, SpeechCredentials, Boolean) -> SpeechCredentials,
    private val checkRecognitionProfile: suspend (SpeechSettings) -> Unit,
) {
    private val saveMutex = Mutex()
    private val credentialChanges = mutableMapOf<SpeechCredentialField, String>()
    val hasCredentialChanges: Boolean get() = credentialChanges.isNotEmpty()

    suspend fun update(transform: (SpeechSettings) -> SpeechSettings) {
        saveMutex.withLock { saveSettings(transform(loadSettings())) }
    }

    fun changeCredential(stored: SpeechCredentials, field: SpeechCredentialField, value: String): SpeechCredentials {
        val updated = stored.withValue(field, value)
        credentialChanges[field] = value
        return updated
    }

    /** Capture edits before the caller launches its save coroutine. Reused secrets are for validation only. */
    fun prepareSave(settings: SpeechSettings, stored: SpeechCredentials, synthesis: Boolean?): suspend () -> Unit {
        val changes = credentialChanges.toMap()
        return {
            if (synthesis != null && (!synthesis || settings.tts != TtsProvider.NONE)) {
                validateSpeechSettings(settings, resolveCredentials(settings, stored, synthesis), synthesis)
            }
            if (changes.isNotEmpty()) {
                updateCredentials(changes)
                changes.forEach { (field, value) ->
                    if (credentialChanges[field] == value) credentialChanges.remove(field)
                }
            }
            saveSettings(settings)
        }
    }

    suspend fun readiness(settings: SpeechSettings, synthesis: Boolean): Readiness {
        if (synthesis && settings.tts == TtsProvider.NONE || !synthesis && !settings.recognitionEnabled) {
            return Readiness.Disabled
        }
        return withContext(Dispatchers.IO) {
            try {
                if (synthesis) {
                    val effective = resolveCredentials(settings, loadCredentials(), true)
                    validateSpeechSettings(settings, effective, true)
                } else {
                    checkRecognitionProfile(settings)
                }
                Readiness.Ready
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Readiness.Failed(error.speechFailure())
            }
        }
    }

    sealed interface Readiness {
        data object Disabled : Readiness
        data object Ready : Readiness
        class Failed(val error: SpeechFailure) : Readiness
    }

    fun connectionSources(settings: SpeechSettings, synthesis: Boolean): List<SpeechConnectionSource> {
        val source = if (synthesis) settings.ttsConnectionSource else settings.asrConnectionSource
        return buildList {
            add(SpeechConnectionSource.DEFAULT)
            if (synthesis && resolver.canReuseRecognition(settings) || source == SpeechConnectionSource.RECOGNITION) {
                add(SpeechConnectionSource.RECOGNITION)
            }
            if (resolver.cloudConnection(settings, synthesis) != null || source == SpeechConnectionSource.CLOUD) {
                add(SpeechConnectionSource.CLOUD)
            }
        }
    }

    fun supportsProviderAccount(settings: SpeechSettings, synthesis: Boolean): Boolean =
        resolver.supportsProviderAccount(settings, synthesis)

    fun accountOptions(
        settings: SpeechSettings,
        stored: SpeechCredentials,
        synthesis: Boolean,
        providers: List<ProviderSetting>,
    ) = AccountOptions(
        choices = resolver.accounts(settings, synthesis, providers),
        bound = if (synthesis) settings.ttsAccountId else settings.asrAccountId,
        dedicated = resolver.hasDedicatedKey(settings, stored, synthesis),
    )

    class AccountOptions internal constructor(
        val choices: List<ProviderSetting>,
        val bound: String?,
        val dedicated: Boolean,
    ) {
        val missing = bound != null && choices.none { it.id == bound }
        val autoSource = choices.singleOrNull()?.takeUnless { dedicated }
        val hidesDedicatedKey = bound != null || autoSource != null
    }
}
