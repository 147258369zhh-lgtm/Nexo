package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway

data class GatewayModelRoute(
    val id: String,
    val name: String,
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val createdAt: Long = 0L,
    val supportsTools: Boolean = true,
    val supportsTemperature: Boolean? = null,
    val rejectsGenerationOverrides: Boolean = false,
)

object NexoGatewayModelCatalog {
    fun chatRoutes(providers: List<ProviderSetting>): List<GatewayModelRoute> = providers
        .asSequence()
        .filter(ProviderSetting::hasUsableConnection)
        .flatMap { provider ->
            provider.models.asSequence()
                .filter { it.isEnabled && it.isChatModel() }
                .filter { provider.chatSelectionIssue(it) == null }
                .map { model -> toRoute(provider, model) }
        }
        .distinctBy(GatewayModelRoute::id)
        .toList()

    fun mediaRoutes(providers: List<ProviderSetting>): List<GatewayModelRoute> = providers
        .asSequence()
        .filter(ProviderSetting::hasUsableConnection)
        .flatMap { provider ->
            provider.models.asSequence()
                .filter {
                    it.isEnabled && (
                        it.outputModalities.any { modality -> modality.equals(Model.IMAGE_MODALITY, true) } ||
                            it.modelId.contains("image", true) ||
                            it.modelId.contains("seedream", true)
                        )
                }
                .map { model -> toRoute(provider, model) }
        }
        .distinctBy(GatewayModelRoute::id)
        .toList()

    private fun toRoute(provider: ProviderSetting, model: Model): GatewayModelRoute = GatewayModelRoute(
        id = externalId(provider.id, model.modelId),
        name = model.displayName.ifBlank { model.modelId },
        providerId = provider.id,
        providerName = provider.name,
        modelId = model.modelId,
        createdAt = model.createdAt,
        supportsTools = model.supportsTools,
        supportsTemperature = model.supportsTemperature,
        rejectsGenerationOverrides = provider.usesEmbeddedMagpie || provider.usesMagpieGateway,
    )

    fun resolve(requested: String, routes: List<GatewayModelRoute>): GatewayModelRoute? {
        val exact = routes.firstOrNull { it.id == requested }
        if (exact != null) return exact
        return routes.singleOrNull { it.modelId == requested }
    }

    fun externalId(providerId: String, modelId: String): String = "$providerId/$modelId"
}
