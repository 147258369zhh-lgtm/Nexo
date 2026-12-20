package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.TinkAliasStore

import android.content.Context
import io.github.mangi.nexo.agent.control.SettingsControlService
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechCredentialField
import io.github.mangi.nexo.data.model.SpeechSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

class SpeechConfigurationStore(
    private val preferences: SettingsStorage,
    private val control: (Context) -> SettingsControlService,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val credentialsMutex = Mutex()

    fun settingsFlow(): Flow<SpeechSettings> = preferences.speechSettingsFlow()
    suspend fun settings(): SpeechSettings = preferences.speechSettings()
    suspend fun save(settings: SpeechSettings) {
        control(preferences.applicationContext()).applyJson(
            "settings.speech", org.json.JSONObject().put("value", org.json.JSONObject(json.encodeToString(settings))),
            io.github.zhh_lgtm.nexo.application.api.SettingsActorKind.LOCAL_USER)
    }

    suspend fun saveAfterWarmup(settings: SpeechSettings, expectedRevision: Long) {
        control(preferences.applicationContext()).applyAfterWarmup(
            "settings.speech", org.json.JSONObject().put("value", org.json.JSONObject(json.encodeToString(settings))),
            expectedRevision,
        )
    }

    suspend fun credentials(context: Context): SpeechCredentials = withContext(Dispatchers.IO) {
        try {
            val raw = credentialSlots(context).load("credentials") ?: return@withContext SpeechCredentials()
            json.decodeFromString<SpeechCredentials>(raw)
        } catch (stop: java.util.concurrent.CancellationException) {
            throw stop
        } catch (stop: InterruptedException) {
            throw stop
        } catch (_: Exception) {
            throw SpeechCredentialsUnavailable()
        }
    }

    suspend fun saveCredentials(context: Context, credentials: SpeechCredentials) = credentialsMutex.withLock {
        writeCredentials(context, credentials)
    }

    /** Merge only edited fields; unreadable stored credentials must never become an empty draft. */
    suspend fun updateCredentials(context: Context, changes: Map<SpeechCredentialField, String>): SpeechCredentials =
        credentialsMutex.withLock {
            val current = credentials(context)
            if (changes.isEmpty()) return@withLock current
            val updated = changes.entries.fold(current) { value, (field, secret) -> value.withValue(field, secret) }
            writeCredentials(context, updated)
            updated
        }

    private suspend fun writeCredentials(context: Context, credentials: SpeechCredentials) = withContext(Dispatchers.IO) {
        credentialSlots(context).saveReplacing("credentials", json.encodeToString(credentials), null)
        Unit
    }

    private fun credentialSlots(context: Context): io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore =
        TinkAliasStore.legacyPrefs(context, "nexo_speech_secrets", "nexo_speech_credentials_v1")
}
