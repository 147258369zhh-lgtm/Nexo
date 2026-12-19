package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.toModelEntities
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.withModels
import io.github.mangi.nexo.data.model.withSortOrder
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.model.ProviderSourceTypes

internal suspend fun ProviderStore<*>.mergeBuiltInsLocked() {
    val current = allProviders()
    val dismissed = preferences.deletedBuiltInProviderIds()
    val alreadySeeded = preferences.isBuiltInsSeeded() || preferences.officialModelCatalogRevision() > 0
    if (current.isEmpty()) {
        if (alreadySeeded && dismissed.isNotEmpty()) {
            return
        }
        val initial = BuiltinProviders.PROVIDERS
            .filterNot { it.id in dismissed }
            .map(::seedOfficialModelsIfEmpty)
        if (initial.isNotEmpty()) {
            insertProviders(initial)
        }
        preferences.markBuiltInsSeeded()
        preferences.setOfficialModelCatalogRevision(OfficialModelCatalog.CURRENT_REVISION)
        return
    }

    val existingIds = current.mapTo(mutableSetOf()) { it.id }
    healPersistedGatewayNames()
    val missing = BuiltinProviders.PROVIDERS.filterNot { it.id in existingIds || it.id in dismissed }
    if (missing.isNotEmpty()) {
        val nextOrder = (current.maxOfOrNull { it.sortOrder } ?: -1) + 1
        insertProviders(missing.mapIndexed { index, provider ->
            seedOfficialModelsIfEmpty(provider.withSortOrder(nextOrder + index))
        })
    }
    preferences.markBuiltInsSeeded()
    val appliedRevision = preferences.officialModelCatalogRevision()
    if (appliedRevision < OfficialModelCatalog.CURRENT_REVISION) {
        if (appliedRevision < 2) {
            current.filter(::isBuiltInOfficialOpenAiProvider)
                .forEach { refreshOpenAiPresets(it, appliedRevision) }
        }
        current.filter {
            it.isBuiltIn && it.authMode == ProviderAuthModes.API_KEY && BuiltinProviders.providerById(it.id) != null
        }.forEach { provider ->
            val additions = if (ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.OPENAI) {
                emptyList()
            } else OfficialModelCatalog.modelsAddedSince(provider, appliedRevision)
            dao().appendModelsIfAbsent(
                providerId = provider.id,
                candidates = provider.withModels(additions).toModelEntities(),
            )
            if (appliedRevision < 1) {
                refreshLegacyCatalogReasoningCapabilities(provider)
            }
        }
        if (appliedRevision < 6) {
            current.forEach { provider ->
                fillKnownCatalogCapabilities(requireNotNull(providerById(provider.id)))
            }
        }
        preferences.setOfficialModelCatalogRevision(OfficialModelCatalog.CURRENT_REVISION)
    }
}

private suspend fun ProviderStore<*>.refreshOpenAiPresets(provider: ProviderSetting, revision: Int) {
    val currentPresets = OfficialModelCatalog.modelsForProvider(provider)
    val currentIds = currentPresets.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
    val retained = provider.models.filter { it.source != ModelSource.CATALOG || it.modelId.normalizedModelId() in currentIds }
    // 已有远端目录或用户清空的连接不能再由预设填充。
    val additions = if (provider.models.any { it.source == ModelSource.CATALOG } &&
        provider.models.none { it.source == ModelSource.REMOTE }
    ) OfficialModelCatalog.modelsAddedSince(provider, revision) else emptyList()
    val existingIds = retained.mapTo(mutableSetOf()) { it.modelId.normalizedModelId() }
    val nextOrder = (retained.maxOfOrNull { it.sortOrder } ?: -1) + 1
    val updated = retained + additions.filterNot { it.modelId.normalizedModelId() in existingIds }
        .mapIndexed { index, model -> model.copy(id = newId(), sortOrder = nextOrder + index) }
    if (updated != provider.models) replaceModelsLocked(provider.id, updated)
}

/**
 * Catalog migrations are owned by the bundled official providers. A custom or OAuth
 * provider may also resolve to the OpenAI API format, but its model IDs belong to the user
 * (or the signed-in account) and must never be replaced by the bundled catalog.
 */
private fun isBuiltInOfficialOpenAiProvider(provider: ProviderSetting): Boolean =
    provider.isBuiltIn &&
        BuiltinProviders.providerById(provider.id) != null &&
        ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.OPENAI

private suspend fun ProviderStore<*>.fillKnownCatalogCapabilities(provider: ProviderSetting) {
    val presets = OfficialModelCatalog.modelsForProvider(provider).associateBy { it.modelId.normalizedModelId() }
    val updated = provider.models.map { model ->
        val preset = presets[model.modelId.normalizedModelId()] ?: return@map model
        if (model.source == ModelSource.MANUAL) return@map model
        val catalogWindow = if (model.source == ModelSource.REMOTE) {
            model.contextWindow
        } else {
            preset.contextWindow ?: model.contextWindow
        }
        val useCatalogCapabilities = model.source == ModelSource.CATALOG && model.attachment == null &&
            model.inputModalities.map(String::lowercase) == listOf(Model.TEXT_MODALITY)
        val repaired = model.copy(
            contextWindow = model.contextWindow ?: catalogWindow,
            inputModalities = if (useCatalogCapabilities) preset.inputModalities else model.inputModalities,
            outputModalities = if (model.source == ModelSource.CATALOG &&
                model.outputModalities.map(String::lowercase) == listOf(Model.TEXT_MODALITY)
            ) preset.outputModalities else model.outputModalities,
            attachment = model.attachment ?: preset.attachment.takeIf { model.source == ModelSource.CATALOG },
            toolCall = model.toolCall ?: preset.toolCall.takeIf { model.source == ModelSource.CATALOG },
            reasoning = model.reasoning ?: preset.reasoning.takeIf { model.source == ModelSource.CATALOG },
            reasoningCapabilities = if (model.reasoning == false) {
                null
            } else {
                model.reasoningCapabilities ?: preset.reasoningCapabilities.takeIf { model.source == ModelSource.CATALOG }
            },
            structuredOutput = model.structuredOutput
                ?: preset.structuredOutput.takeIf { model.source == ModelSource.CATALOG },
            supportsTemperature = model.supportsTemperature
                ?: preset.supportsTemperature.takeIf { model.source == ModelSource.CATALOG },
        )
        if (repaired == model) model else repaired
    }
    if (updated != provider.models) replaceModelsLocked(provider.id, updated)
}

private suspend fun ProviderStore<*>.healPersistedGatewayNames() {
    dao().providers().forEach { row ->
        val healed = normalizeGatewayDisplayName(
            id = row.provider.id,
            endpointMode = row.provider.endpointMode,
            rawName = row.provider.name,
        )
        if (healed != row.provider.name) {
            dao().updateProvider(row.provider.copy(name = healed))
        }
    }
}

internal fun seedOfficialModelsIfEmpty(provider: ProviderSetting): ProviderSetting {
    if (provider.models.isNotEmpty() || ProviderAuthModes.isOAuth(provider.authMode)) return provider
    val seededModels = OfficialModelCatalog.modelsForProvider(provider)
    return if (seededModels.isEmpty()) provider else provider.withModels(seededModels)
}

private suspend fun ProviderStore<*>.refreshLegacyCatalogReasoningCapabilities(provider: ProviderSetting) {
    val legacyCapabilities = when (provider.id) {
        BuiltinProviders.ANTHROPIC_ID -> mapOf("claude-fable-5" to ModelReasoningCapabilities(
            supportedEfforts = listOf(
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH,
                ReasoningEffort.MAX,
            ),
            defaultEffort = ReasoningEffort.HIGH,
            defaultEnabled = true,
            canDisable = true,
        ))
        BuiltinProviders.STEPFUN_ID -> mapOf("step-3.7-flash" to ModelReasoningCapabilities(
            defaultEnabled = true,
            mandatory = true,
        ))
        else -> return
    }
    val updatedJsonByModelId = provider.withModels(OfficialModelCatalog.modelsForProvider(provider))
        .toModelEntities()
        .associate { it.modelId to it.reasoningCapabilitiesJson }
    val storedRowsById = dao().models(provider.id).associateBy { it.id }
    provider.models.forEach { storedModel ->
        val previousCapabilities = legacyCapabilities[storedModel.modelId] ?: return@forEach
        if (storedModel.source != ModelSource.CATALOG ||
            storedModel.reasoningCapabilities != previousCapabilities
        ) return@forEach
        val updatedJson = updatedJsonByModelId[storedModel.modelId] ?: return@forEach
        val storedRow = storedRowsById[storedModel.id] ?: return@forEach
        if (updatedJson == storedRow.reasoningCapabilitiesJson) return@forEach
        dao().updateCatalogReasoningCapabilitiesIfUnchanged(
            providerId = provider.id,
            modelId = storedModel.id,
            apiModelId = storedModel.modelId,
            previousJson = storedRow.reasoningCapabilitiesJson,
            updatedJson = updatedJson,
        )
    }
}
