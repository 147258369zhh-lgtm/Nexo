package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.repository.ProviderRepository

/** The app owns the model catalog. Plugin installation owns only the declared provider projection. */
internal fun Plugin2Store(
    context: Context,
    secretStore: Plugin2SecretStore = Plugin2SecretStore(context),
): Plugin2Store = Plugin2Store(context, ::synchronizePluginProvider, secretStore)

private suspend fun synchronizePluginProvider(storageId: String, active: Plugin2ProviderRef?) {
    val existing = ProviderRepository.providerById(storageId)
    if (active == null) {
        if (existing != null) ProviderRepository.deleteProvider(storageId)
        return
    }
    val next = OpenAiCompatibleProviderSetting(
        id = storageId,
        name = "${active.name.resolve()} (插件)",
        baseUrl = active.baseUrl,
        sourceType = ProviderSourceTypes.CUSTOM,
        apiKey = "plugin-managed",
        isEnabled = true,
        isBuiltIn = false,
        models = existing?.models ?: emptyList(),
    )
    if (existing == null) ProviderRepository.addProvider(next)
    else ProviderRepository.updateProvider(next)
}
