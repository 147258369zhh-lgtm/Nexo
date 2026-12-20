package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.Settings
import io.github.mangi.nexo.data.repository.ProviderModelStore
import io.github.mangi.nexo.data.repository.ProviderStore
import io.github.mangi.nexo.data.repository.RemoteModelCatalog
import io.github.mangi.nexo.data.repository.RemoteModelSyncResult
import io.github.mangi.nexo.data.repository.RuntimeModelConfiguration
import org.json.JSONObject

class RepositoryCatalogWriter<S : Any>(
    private val providers: ProviderStore<*>,
    private val models: ProviderModelStore,
    private val runtime: RuntimeModelConfiguration<S>,
    private val service: () -> S?,
    private val applyLocal: suspend (String, JSONObject) -> JSONObject,
) : ModelCatalogWriter {
    override suspend fun ensureDefaults() {
        runtime.ensureDefaults(service())
    }

    override suspend fun setGlobalOrder(settings: ModelCandidateSettings) {
        runtime.setModelCandidateSettings(settings)
    }

    override suspend fun setLegacySelection(providerId: String?, modelId: String?) {
        providers.preferences.setSelection(providerId, modelId)
    }

    override suspend fun promoteGlobalModel(providerId: String, modelId: String): Boolean {
        val result = applyLocal(
            "settings.current_model",
            JSONObject().put("providerId", providerId).put("modelId", modelId),
        )
        return result.optBoolean("selected", true)
    }

    override suspend fun setRoleSettings(settings: ModelRoleSettings) {
        runtime.setModelRoleSettings(settings)
    }

    override suspend fun setRoleBinding(keyPrefix: String, binding: ModelRoleBinding?) {
        runtime.setModelRoleBinding(keyPrefix, binding)
    }

    override suspend fun setFloatingAssistantEffort(effort: ReasoningEffort?) {
        runtime.setFloatingAssistantEffort(effort)
    }

    override suspend fun setLocalVoiceModelId(recordId: String?) {
        applyLocal(
            "settings.model_roles",
            JSONObject().put("localVoiceModelId", recordId ?: JSONObject.NULL),
        )
    }

    override suspend fun syncRemoteCatalog(
        catalog: RemoteModelCatalog,
        adoptedModelIds: Set<String>,
    ): RemoteModelSyncResult = models.syncRemoteCatalog(catalog, adoptedModelIds)

    override suspend fun addDiscoveredCatalog(catalog: RemoteModelCatalog): Int =
        models.addDiscoveredCatalog(catalog)

    override suspend fun deleteProvider(providerId: String) {
        providers.deleteProvider(providerId)
    }

    override suspend fun resetBuiltIn(providerId: String) {
        providers.resetBuiltIn(providerId)
    }

    override suspend fun deleteModel(providerId: String, modelId: String) {
        models.deleteModel(providerId, modelId)
    }

    override suspend fun deleteModels(providerId: String, modelIds: Set<String>) {
        models.deleteModels(providerId, modelIds)
    }

    override suspend fun repairSelection(): Settings = providers.repairSelection()

    override suspend fun syncRemotePreferences() {
        runtime.syncToRemotePreferences(service())
    }
}
