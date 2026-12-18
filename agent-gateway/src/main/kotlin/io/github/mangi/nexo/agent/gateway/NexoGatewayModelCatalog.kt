package io.github.mangi.nexo.agent.gateway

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
    fun resolve(requested: String, routes: List<GatewayModelRoute>): GatewayModelRoute? {
        val exact = routes.firstOrNull { it.id == requested }
        if (exact != null) return exact
        return routes.singleOrNull { it.modelId == requested }
    }

    fun externalId(providerId: String, modelId: String): String = "$providerId/$modelId"
}
