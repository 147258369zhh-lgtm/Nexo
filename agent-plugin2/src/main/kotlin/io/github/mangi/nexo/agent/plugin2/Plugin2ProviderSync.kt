package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes

class Plugin2ProviderSync(
    private val find: suspend (String) -> ProviderSetting?,
    private val add: suspend (ProviderSetting) -> Unit,
    private val update: suspend (ProviderSetting) -> Unit,
    private val remove: suspend (String) -> Unit,
) {
    suspend fun synchronize(storageId: String, active: Plugin2ProviderRef?) {
        val existing = find(storageId)
        if (active == null) {
            if (existing != null) remove(storageId)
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
        if (existing == null) add(next)
        else update(next)
    }
}
