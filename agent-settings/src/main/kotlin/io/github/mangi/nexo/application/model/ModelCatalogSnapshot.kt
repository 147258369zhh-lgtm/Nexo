package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CatalogCapability
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.catalogCapabilities
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.modelCatalogSource
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.mangi.nexo.data.repository.ProviderHealthRecord

enum class CatalogLoadState {
    LOADING,
    LOADED,
    FAILED,
}

data class CatalogPickerOption(
    val id: String,
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val modelId: String,
    val displayName: String,
    val contextWindow: Int?,
    val capabilities: List<CatalogCapability> = emptyList(),
    val source: String = "在线",
    val selectionIssue: String? = null,
    val health: ModelHealthRecord? = null,
) {
    val canSelect: Boolean get() = selectionIssue == null
}

data class CatalogPickerGroup(
    val providerId: String,
    val providerName: String,
    val providerSourceType: String,
    val models: List<CatalogPickerOption>,
)

/**
 * Single immutable snapshot projected from providers, global order, role bindings, health,
 * and installed local models. Every consumer (Settings, Chat, Meeting, Tasks, Runtime) reads
 * the exact same revision without re-querying Room/DataStore separately.
 */
data class ModelCatalogSnapshot(
    val loadState: CatalogLoadState = CatalogLoadState.LOADING,
    val providers: List<ProviderSetting> = emptyList(),
    val displayProviders: List<ProviderSetting> = emptyList(),
    val credentialReady: Map<String, Boolean> = emptyMap(),
    val providerHealth: Map<String, ProviderHealthRecord> = emptyMap(),
    val modelHealth: Map<ModelHealthKey, ModelHealthRecord> = emptyMap(),
    val candidateSettings: ModelCandidateSettings = ModelCandidateSettings(globalOrder = true),
    val roleSettings: ModelRoleSettings = ModelRoleSettings(),
    val speechSettings: SpeechSettings = SpeechSettings(),
    val localModels: List<LocalModelRecord> = emptyList(),
    val routingTable: ModelRoleRoutingTable = ModelRoleRoutingTable(),
    val pickerGroups: List<CatalogPickerGroup> = emptyList(),
    val primaryChat: ResolvedModelTarget? = routingTable.primaryChat,
    val backgroundLight: ResolvedModelTarget? = routingTable.backgroundLight,
    val visionFallback: ResolvedModelTarget? = routingTable.visionFallback,
    val localVoice: LocalVoiceBinding = routingTable.localVoice,
    val fallbackChain: List<FallbackChainEntry> = routingTable.fallbackChain,
    val fallbackSettings: ModelFallbackSettings = ModelFallbackSettings(),
    val revision: Long = 0L,
) {
    fun providerById(providerId: String): ProviderSetting? =
        providers.firstOrNull { it.id == providerId }

    fun displayProviderById(providerId: String): ProviderSetting? =
        displayProviders.firstOrNull { it.id == providerId }

    fun isCredentialReady(providerId: String): Boolean =
        credentialReady[providerId] == true

    /** Catalog order, without applying the stricter interactive chat picker filters. */
    fun enabledModelsWithCredentials(): Sequence<ProviderModel> = providers.asSequence()
        .filter { it.isEnabled && isCredentialReady(it.id) }
        .flatMap { provider ->
            provider.models.asSequence().filter { it.isEnabled }.map { ProviderModel(provider, it) }
        }

    fun primaryPickerOption(): CatalogPickerOption? {
        val target = primaryChat ?: return null
        return pickerGroups.firstOrNull { it.providerId == target.providerId }
            ?.models
            ?.firstOrNull { it.id == target.modelId && it.canSelect }
    }
}

object ModelCatalogProjector {

    fun project(
        providers: List<ProviderSetting>,
        candidateSettings: ModelCandidateSettings,
        roleSettings: ModelRoleSettings,
        legacySelectedProviderId: String?,
        legacySelectedModelId: String?,
        fallbackSettings: ModelFallbackSettings = ModelFallbackSettings(),
        speechSettings: SpeechSettings = SpeechSettings(),
        providerHealth: Map<String, ProviderHealthRecord> = emptyMap(),
        modelHealth: Map<ModelHealthKey, ModelHealthRecord> = emptyMap(),
        localModels: List<LocalModelRecord> = emptyList(),
        revision: Long = 1L,
        credentialChecker: (ProviderSetting) -> Boolean = ProviderSetting::hasUsableConnection,
    ): ModelCatalogSnapshot {
        val sortedProviders = providers.sortedBy(ProviderSetting::sortOrder)
        val credentialReady = sortedProviders.associate { provider ->
            provider.id to (provider.isEnabled && credentialChecker(provider))
        }
        val displayProviders = sortedProviders.map(::stripSecrets)
        val normalizedRoles = roleSettings.normalized()
        val routingTable = ModelRoleRouter.buildRoutingTable(
            providers = sortedProviders,
            candidateSettings = candidateSettings,
            roleSettings = normalizedRoles,
            legacySelectedProviderId = legacySelectedProviderId,
            legacySelectedModelId = legacySelectedModelId,
            fallbackSettings = fallbackSettings,
            speechSettings = speechSettings,
            localModels = localModels,
            credentialReady = credentialReady,
        )
        val pickerGroups = projectPickerGroups(sortedProviders, credentialReady, modelHealth)
        return ModelCatalogSnapshot(
            loadState = CatalogLoadState.LOADED,
            providers = sortedProviders,
            displayProviders = displayProviders,
            credentialReady = credentialReady,
            providerHealth = providerHealth,
            modelHealth = modelHealth,
            candidateSettings = routingTable.effectiveCandidateSettings,
            fallbackSettings = fallbackSettings.normalized(),
            roleSettings = normalizedRoles,
            speechSettings = speechSettings,
            localModels = localModels,
            routingTable = routingTable,
            pickerGroups = pickerGroups,
            primaryChat = routingTable.primaryChat,
            backgroundLight = routingTable.backgroundLight,
            visionFallback = routingTable.visionFallback,
            localVoice = routingTable.localVoice,
            fallbackChain = routingTable.fallbackChain,
            revision = revision,
        )
    }

    fun stripSecrets(provider: ProviderSetting): ProviderSetting {
        val safeModels = provider.models.map { model ->
            model.copy(customHeaders = emptyList(), customBody = emptyList())
        }
        return when (provider) {
            is OpenAiCompatibleProviderSetting -> provider.copy(
                apiKey = "",
                systemPrompt = null,
                customHeaders = emptyList(),
                customBody = emptyList(),
                models = safeModels,
            )
            is AnthropicProviderSetting -> provider.copy(
                apiKey = "",
                systemPrompt = null,
                customHeaders = emptyList(),
                customBody = emptyList(),
                models = safeModels,
            )
            is GeminiProviderSetting -> provider.copy(
                apiKey = "",
                systemPrompt = null,
                customHeaders = emptyList(),
                customBody = emptyList(),
                models = safeModels,
            )
            is CustomProviderSetting -> provider.copy(
                apiKey = "",
                systemPrompt = null,
                customHeaders = emptyList(),
                customBody = emptyList(),
                models = safeModels,
            )
        }
    }

    private fun projectPickerGroups(
        providers: List<ProviderSetting>,
        credentialReady: Map<String, Boolean>,
        modelHealth: Map<ModelHealthKey, ModelHealthRecord>,
    ): List<CatalogPickerGroup> = providers.mapNotNull { provider ->
        val sourceType = ProviderSourceRegistry.resolve(provider)
        val credOk = credentialReady[provider.id] == true
        val options = provider.models.sortedBy(Model::sortOrder).map { model ->
            val issue = when {
                !provider.isEnabled -> "服务商已停用"
                !model.isEnabled -> "模型已停用"
                !credOk -> "连接未配置"
                else -> provider.chatSelectionIssue(model)
            }
            CatalogPickerOption(
                id = model.id,
                providerId = provider.id,
                providerName = provider.name,
                providerSourceType = sourceType,
                modelId = model.modelId,
                displayName = model.displayName.ifBlank { model.modelId },
                contextWindow = model.effectiveContextWindow,
                capabilities = model.catalogCapabilities(),
                source = provider.modelCatalogSource(model),
                selectionIssue = issue,
                health = modelHealth[ModelHealthKey(provider.id, model.id)]
                    ?.takeIf { it.wireModelId == model.modelId },
            )
        }
        options.takeIf(List<*>::isNotEmpty)?.let {
            CatalogPickerGroup(
                providerId = provider.id,
                providerName = provider.name,
                providerSourceType = sourceType,
                models = it,
            )
        }
    }
}
