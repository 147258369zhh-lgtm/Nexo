package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.runtimeProviderType

internal object ProviderSourceRegistry {
    fun resolve(provider: ProviderSetting): String = ProviderSourceResolver.resolve(
        providerId = provider.id,
        sourceType = provider.sourceType,
        baseUrl = provider.baseUrl,
        providerType = provider.runtimeProviderType,
        authMode = provider.authMode,
    )
}
