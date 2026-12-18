package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.repository.ProviderRepository

internal data class GatewayModelRoute(
    val id: String,
    val name: String,
    val provider: ProviderSetting,
    val model: Model,
)

internal object NexoGatewayModelCatalog {
    suspend fun list(): List<GatewayModelRoute> = ProviderRepository.allProviders()
        .asSequence()
        .filter(ProviderSetting::hasUsableConnection)
        .flatMap { provider ->
            provider.models.asSequence()
                .filter { it.isEnabled && it.isChatModel() }
                .filter { provider.chatSelectionIssue(it) == null }
                .map { model ->
                    GatewayModelRoute(
                        id = externalId(provider.id, model.modelId),
                        name = model.displayName.ifBlank { model.modelId },
                        provider = provider,
                        model = model,
                    )
                }
        }
        .distinctBy(GatewayModelRoute::id)
        .toList()

    suspend fun media(): List<GatewayModelRoute> = ProviderRepository.allProviders()
        .asSequence()
        .filter(ProviderSetting::hasUsableConnection)
        .flatMap { provider ->
            provider.models.asSequence()
                .filter { it.isEnabled && (it.outputModalities.any { modality -> modality.equals(Model.IMAGE_MODALITY, true) } ||
                    it.modelId.contains("image", true) || it.modelId.contains("seedream", true)) }
                .map { model ->
                    GatewayModelRoute(
                        id = externalId(provider.id, model.modelId),
                        name = model.displayName.ifBlank { model.modelId },
                        provider = provider,
                        model = model,
                    )
                }
        }
        .distinctBy(GatewayModelRoute::id)
        .toList()

    fun resolve(requested: String, routes: List<GatewayModelRoute>): GatewayModelRoute? {
        val exact = routes.firstOrNull { it.id == requested }
        if (exact != null) return exact
        return routes.singleOrNull { it.model.modelId == requested }
    }

    fun externalId(providerId: String, modelId: String): String = "$providerId/$modelId"
}
