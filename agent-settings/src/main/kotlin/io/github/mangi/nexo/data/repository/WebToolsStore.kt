package io.github.mangi.nexo.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.WebToolsRuntimeConfig
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.DeepSeekWebConfig
import io.github.mangi.nexo.data.model.WebToolsCredentials
import io.github.mangi.nexo.data.model.WebToolsSettings
import io.github.mangi.nexo.data.provider.SharedProviderCredentials
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class WebToolsStore(
    private val preferences: SettingsStorage,
    private val providers: suspend () -> List<ProviderSetting>,
) {
    private companion object {
        const val PREFS_NAME = "nexo_web_tools_secrets"
        const val KEY_CREDENTIALS = "credentials"
        const val KEYSTORE_ALIAS = "nexo_web_tools_credentials_v1"
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun settingsFlow(): Flow<WebToolsSettings> = preferences.webToolsSettingsFlow()

    suspend fun settings(): WebToolsSettings = preferences.webToolsSettings()

    suspend fun save(settings: WebToolsSettings) = preferences.setWebToolsSettings(settings)

    suspend fun credentials(context: Context): WebToolsCredentials = withContext(Dispatchers.IO) {
        val encoded = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CREDENTIALS, null) ?: return@withContext WebToolsCredentials()
        try {
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, 12))
            json.decodeFromString<WebToolsCredentials>(
                cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8),
            )
        } catch (_: Exception) {
            throw WebToolsCredentialsUnavailable()
        }
    }

    suspend fun saveCredentials(context: Context, credentials: WebToolsCredentials) = withContext(Dispatchers.IO) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.iv + cipher.doFinal(json.encodeToString(credentials).toByteArray(Charsets.UTF_8))
        check(
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CREDENTIALS, Base64.getEncoder().encodeToString(encrypted))
                .commit(),
        ) {
            "网页工具凭据保存失败"
        }
    }

    suspend fun hasSharedDeepSeekWebKey(baseUrl: String, accountId: String? = null): Boolean =
        sharedDeepSeekWebKey(baseUrl, accountId) != null

    private suspend fun sharedDeepSeekWebKey(baseUrl: String, accountId: String?): String? =
        SharedProviderCredentials.deepSeek(
            baseUrl.ifBlank { DeepSeekWebConfig.DEFAULT_BASE_URL },
            SharedProviderCredentials.accountScope(providers(), accountId),
        )

    suspend fun resolveRuntimeConfig(context: Context): WebToolsRuntimeConfig = withContext(Dispatchers.IO) {
        val settings = runCatching { settings() }.getOrDefault(WebToolsSettings())
        val stored = try { credentials(context) } catch (_: WebToolsCredentialsUnavailable) { null }
        val credentials = stored ?: WebToolsCredentials()
        val deepSeekBaseUrl = settings.deepSeek.baseUrl.trim().ifEmpty { DeepSeekWebConfig.DEFAULT_BASE_URL }
        val deepSeekApiKey = when {
            settings.deepSeekAccountId != null -> sharedDeepSeekWebKey(deepSeekBaseUrl, settings.deepSeekAccountId).orEmpty()
            stored == null -> ""
            else -> credentials.deepSeekApiKey.trim().ifEmpty { sharedDeepSeekWebKey(deepSeekBaseUrl, null).orEmpty() }
        }
        val sharedOrigin = settings.customFetchSearchAccountOrigin
        val sharedFetchKey = if (sharedOrigin != null && sharedOrigin ==
            io.github.mangi.nexo.data.provider.webSearchReadSharedOrigin(settings)) credentials.customSearchApiKey.trim() else ""
        WebToolsRuntimeConfig(
            searchBackend = settings.searchBackend,
            fetchBackend = settings.fetchBackend,
            deepSeekBaseUrl = deepSeekBaseUrl,
            deepSeekApiKey = deepSeekApiKey,
            customSearch = settings.customSearch,
            customSearchApiKey = credentials.customSearchApiKey.trim(),
            customFetch = settings.customFetch,
            customFetchApiKey = if (sharedOrigin != null) sharedFetchKey else credentials.customFetchApiKey.trim(),
            customFetchAccountUnavailable = sharedOrigin != null && sharedFetchKey.isBlank(),
        )
    }

    @Synchronized
    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            generateKey()
        }
    }
}

class WebToolsCredentialsUnavailable : Exception("网页工具凭据无法解密，请重新填写并保存")
