package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.data.repository.ProviderRepository

internal fun AgentTokenPriceStore(context: Context) = AgentTokenPriceStore(context) { providerId, modelId ->
    if (ProviderRepository.isInitialized()) {
        val provider = ProviderRepository.providerByIdSync(providerId)
        provider?.models?.firstOrNull { it.id == modelId || it.modelId == modelId }?.modelId ?: modelId
    } else {
        modelId
    }
}
