package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.control.WebToolsSettingsControlProvider
import io.github.mangi.nexo.data.model.WebToolsCredentials
import io.github.mangi.nexo.data.model.WebToolsSettings
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

class WebToolsSettingsService(
    context: Context,
    private val provider: WebToolsSettingsControlProvider,
    private val mutate: suspend (String, JSONObject, String, suspend () -> JSONObject) -> JSONObject,
) {
    private val store = provider.store
    private val context = context.applicationContext
    suspend fun save(config: WebToolsSettings, credentials: WebToolsCredentials) {
        validateWebToolsConfiguration(config, credentials, store.hasSharedDeepSeekWebKey(config.deepSeek.baseUrl, config.deepSeekAccountId))
        val before = store.settings()
        // Never replace unreadable encrypted credentials with an empty draft.
        val oldSecrets = store.credentials(context)
        val privateBefore = provider.privateHash(context, before)
        val privateChange = oldSecrets != credentials || config.customSearch.headersText != before.customSearch.headersText ||
            config.customFetch.headersText != before.customFetch.headersText || config.customSearch.bodyTemplate != before.customSearch.bodyTemplate ||
            config.customFetch.bodyTemplate != before.customFetch.bodyTemplate || config.customSearch.url != before.customSearch.url ||
            config.customFetch.url != before.customFetch.url || config.deepSeek.baseUrl != before.deepSeek.baseUrl
        val parameters = JSONObject().put("value", provider.publicValue(config)).put("privateChange", privateChange)
        mutate("settings.web_tools", parameters, "web_tools_settings") {
            check(store.settings() == before && provider.privateHash(context, before) == privateBefore) {
                "网页工具配置已变化，请重新打开"
            }
            val secretPrefs = context.getSharedPreferences("nexo_web_tools_secrets", Context.MODE_PRIVATE)
            val encryptedBefore = secretPrefs.getString("credentials", null)
            withContext(NonCancellable) {
                try {
                    if (oldSecrets != credentials) store.saveCredentials(context, credentials)
                    store.save(config)
                } catch (failure: Exception) {
                    if (store.settings() == before && !secretPrefs.edit().putString("credentials", encryptedBefore).commit())
                        throw IllegalStateException("网页设置保存结果未确认，请核对配置后重试", failure)
                    throw failure
                }
            }
            provider.snapshot(context, privateChange)
        }
    }
}
