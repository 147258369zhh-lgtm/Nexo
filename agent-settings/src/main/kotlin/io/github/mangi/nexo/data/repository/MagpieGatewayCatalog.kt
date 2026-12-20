package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MagpieGatewayCatalog(
    private val providers: ProviderStore<*>,
    private val models: ProviderModelStore,
    private val saveProvider: suspend (Context, ProviderSetting) -> ProviderSetting,
    private val fetch: suspend (ProviderSetting) -> RemoteModelCatalog,
    private val syncPreferences: suspend () -> Unit,
) {
    suspend fun sync(context: Context): Int {
        val existingGateway = withContext(Dispatchers.IO) {
            providers.providerById(EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID)
        } as? OpenAiCompatibleProviderSetting
        val gatewayProvider = existingGateway?.copy(
            name = normalizeGatewayDisplayName(existingGateway.id, EmbeddedMagpieConnection.GATEWAY_MODE, existingGateway.name),
            isEnabled = true,
            endpointMode = EmbeddedMagpieConnection.GATEWAY_MODE,
        ) ?: OpenAiCompatibleProviderSetting(
            id = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            name = "账号网关",
            baseUrl = EmbeddedMagpieConnection.GATEWAY_DEFAULT_BASE_URL,
            sourceType = ProviderSourceTypes.CUSTOM,
            apiKey = "",
            isEnabled = true,
            isBuiltIn = false,
            endpointMode = EmbeddedMagpieConnection.GATEWAY_MODE,
            authMode = ProviderAuthModes.API_KEY,
        )
        val saved = withContext(Dispatchers.IO) {
            saveProvider(context.applicationContext, gatewayProvider)
        }
        val catalog = fetch(saved)
        val result = models.syncRemoteCatalog(catalog)
        syncPreferences()
        return result.fetchedCount
    }

    suspend fun refreshIfStale(context: Context, enabledAgents: List<String>) {
        val provider = withContext(Dispatchers.IO) {
            providers.providerById(EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID)
        }
        if (needsGatewayRefresh(provider, enabledAgents)) sync(context)
    }
}

internal fun needsGatewayRefresh(provider: ProviderSetting?, enabledAgents: List<String>): Boolean {
    val hasMultiAccountAgent = enabledAgents.groupingBy { it.lowercase() }.eachCount().any { it.value >= 2 }
    return provider == null ||
        provider.models.isEmpty() ||
        provider.models.any { it.upstreamProviderName.isNullOrBlank() } ||
        (hasMultiAccountAgent && provider.models.none { '@' in it.modelId.substringBefore('/') })
}
