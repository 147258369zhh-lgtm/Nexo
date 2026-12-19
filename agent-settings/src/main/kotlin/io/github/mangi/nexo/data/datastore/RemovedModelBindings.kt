package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleSettings
import kotlinx.serialization.SerializationException

internal val MODEL_ROLE_SETTINGS = stringPreferencesKey("model_role_settings_v1")

/** Read and update both sets of bindings inside the same DataStore edit. */
internal fun MutablePreferences.pruneRemovedModelBindings(providerId: String, removed: Set<String>) {
    if (removed.isEmpty()) return
    val storedOrder = this[MODEL_CANDIDATE_SETTINGS]
    if (storedOrder == null || decodeBindingSettings<ModelCandidateSettings>(storedOrder) != null) {
        val order = globalModelOrder()
        val kept = order.candidates.filterNot { it.providerId == providerId && it.modelId in removed }
        if (kept.size != order.candidates.size) {
            this[MODEL_CANDIDATE_SETTINGS] = settingsJson.encodeToString(order.copy(candidates = kept).normalized())
            this[MODEL_SELECTION_REVISION] = (this[MODEL_SELECTION_REVISION] ?: 0L) + 1L
        }
    }
    val raw = this[MODEL_ROLE_SETTINGS] ?: return
    val roles = decodeBindingSettings<ModelRoleSettings>(raw)?.normalized() ?: return
    fun keep(model: String?, provider: String?) =
        model?.takeUnless { it in removed && (provider == null || provider == providerId) }
    // normalized() also drops the associated provider guard if its model is cleared.
    val next = roles.copy(
        auxiliaryModelId = keep(roles.auxiliaryModelId, roles.auxiliaryProviderId),
        compactionModelId = keep(roles.compactionModelId, roles.compactionProviderId),
        memoryModelId = keep(roles.memoryModelId, roles.memoryProviderId),
        learningModelId = keep(roles.learningModelId, roles.learningProviderId),
        transcriptModelId = keep(roles.transcriptModelId, roles.transcriptProviderId),
        promptOptimizationModelId = keep(roles.promptOptimizationModelId, roles.promptOptimizationProviderId),
        notebookModelId = keep(roles.notebookModelId, roles.notebookProviderId),
        appManagerModelId = keep(roles.appManagerModelId, roles.appManagerProviderId),
        floatingAssistantModelId = keep(roles.floatingAssistantModelId, roles.floatingAssistantProviderId),
        visionFallbackModelId = keep(roles.visionFallbackModelId, roles.visionFallbackProviderId),
    ).normalized()
    if (next != roles) this[MODEL_ROLE_SETTINGS] = settingsJson.encodeToString(next)
}

// Preserve unreadable user settings instead of replacing them with a synthesized fallback.
private inline fun <reified T> decodeBindingSettings(raw: String): T? =
    try { settingsJson.decodeFromString<T>(raw) } catch (_: SerializationException) { null }
