package io.github.mangi.nexo.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.nexo.agent.control.SettingsControlService
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechCredentialField
import io.github.mangi.nexo.data.model.SpeechSettings
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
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
        val encoded = context.getSharedPreferences("nexo_speech_secrets", Context.MODE_PRIVATE)
            .getString("credentials", null) ?: return@withContext SpeechCredentials()
        try {
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(create = false), GCMParameterSpec(128, bytes, 0, 12))
            json.decodeFromString<SpeechCredentials>(
                cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8),
            )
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
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(create = true))
        val encrypted = cipher.iv + cipher.doFinal(json.encodeToString(credentials).toByteArray(Charsets.UTF_8))
        check(context.getSharedPreferences("nexo_speech_secrets", Context.MODE_PRIVATE).edit()
            .putString("credentials", Base64.getEncoder().encodeToString(encrypted)).commit()) {
            "语音凭据保存失败"
        }
    }

    @Synchronized
    private fun secretKey(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("nexo_speech_credentials_v1", null) as? SecretKey)?.let { return it }
        check(create) { "Speech credential key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("nexo_speech_credentials_v1",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
}
