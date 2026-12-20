package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.TinkAliasStore

import android.content.Context
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.WebToolsRuntimeConfig
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.DeepSeekWebConfig
import io.github.mangi.nexo.data.model.WebToolsCredentials
import io.github.mangi.nexo.data.model.WebToolsSettings
import io.github.mangi.nexo.data.provider.SharedProviderCredentials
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
        const val KEYSTORE_ALIAS = "nexo_web_tools_credentials_v1"
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun settingsFlow(): Flow<WebToolsSettings> = preferences.webToolsSettingsFlow()

    suspend fun settings(): WebToolsSettings = preferences.webToolsSettings()

    suspend fun save(settings: WebToolsSettings) = preferences.setWebToolsSettings(settings)

    suspend fun credentials(context: Context): WebToolsCredentials = withContext(Dispatchers.IO) {
        try {
            val raw = credentialSlots(context).load("credentials") ?: return@withContext WebToolsCredentials()
            json.decodeFromString<WebToolsCredentials>(raw)
        } catch (stop: java.util.concurrent.CancellationException) {
            throw stop
        } catch (stop: InterruptedException) {
            throw stop
        } catch (_: Exception) {
            throw WebToolsCredentialsUnavailable()
        }
    }

    suspend fun saveCredentials(context: Context, credentials: WebToolsCredentials) = withContext(Dispatchers.IO) {
        credentialSlots(context).saveReplacing("credentials", json.encodeToString(credentials), null)
        Unit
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

    fun credentialSlots(context: Context): io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore =
        TinkAliasStore.legacyPrefs(context, PREFS_NAME, KEYSTORE_ALIAS)
}

class WebToolsCredentialsUnavailable : Exception("网页工具凭据无法解密，请重新填写并保存")
