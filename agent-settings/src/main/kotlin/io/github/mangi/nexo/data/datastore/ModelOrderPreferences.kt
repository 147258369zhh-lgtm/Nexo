package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.AutomationModelSettings
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.migrateGlobalModelOrder
import kotlinx.coroutines.flow.catch

internal val MODEL_SELECTION_REVISION = longPreferencesKey("model_selection_revision_v1")
internal val MODEL_FALLBACK_SETTINGS = stringPreferencesKey("model_fallback_settings_v1")
internal val MODEL_CANDIDATE_SETTINGS = stringPreferencesKey("model_candidate_settings_v1")
internal val AUTOMATION_MODEL_SETTINGS = stringPreferencesKey("automation_model_settings_v1")
internal val SELECTED_PROVIDER_ID = stringPreferencesKey("selected_provider_id")
internal val SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")

/** Values captured by one DataStore read for an atomic order/selection update. */
data class ModelOrderSnapshot(
    val order: ModelCandidateSettings,
    val selectedProviderId: String?,
    val selectedModelId: String?,
    val revision: Long,
    /** Only the per-provider selections touched by this operation. Null means the key did not exist. */
    val remembered: Map<String, String?> = emptyMap(),
)

internal fun Preferences.globalModelOrder(primaryOverride: ModelCandidateBinding? = null): ModelCandidateSettings {
    val stored = this[MODEL_CANDIDATE_SETTINGS]?.let { raw ->
        runCatching { settingsJson.decodeFromString<ModelCandidateSettings>(raw) }.getOrNull()
    } ?: ModelCandidateSettings()
    if (stored.globalOrder) return stored.normalized()
    val backup = this[MODEL_FALLBACK_SETTINGS]?.let { raw ->
        runCatching { settingsJson.decodeFromString<ModelFallbackSettings>(raw).normalized() }.getOrNull()
    }
    val automationEnabled = this[AUTOMATION_MODEL_SETTINGS]?.let { raw ->
        runCatching { settingsJson.decodeFromString<AutomationModelSettings>(raw).candidateRoutingEnabled }.getOrNull()
    } == true
    return migrateGlobalModelOrder(
        legacy = stored,
        primary = primaryOverride ?: ModelCandidateBinding(this[SELECTED_PROVIDER_ID].orEmpty(), this[SELECTED_MODEL_ID].orEmpty()).normalized(),
        backup = backup?.takeIf { it.enabled }?.let {
            ModelCandidateBinding(it.providerId.orEmpty(), it.modelId.orEmpty()).normalized()
        },
        automationEnabled = automationEnabled,
    )
}


/** Compare the repaired primary against the same preference version that is being migrated. */
internal fun MutablePreferences.freezeInheritedOrder(primary: ModelCandidateBinding) {
    val providerId = this[SELECTED_PROVIDER_ID]
    val modelId = this[SELECTED_MODEL_ID]
    val revision = this[MODEL_SELECTION_REVISION] ?: 0L
    val unconfigured = providerId == null && modelId == null && revision == 0L
    if (!unconfigured && (providerId != primary.providerId || modelId != primary.modelId)) return
    val existing = this[MODEL_CANDIDATE_SETTINGS]
    if (existing != null) {
        val stored = try {
            settingsJson.decodeFromString<ModelCandidateSettings>(existing)
        } catch (_: kotlinx.serialization.SerializationException) {
            // An automatic migration must not replace an unreadable user order.
            return
        }
        if (stored.globalOrder) return
    }
    this[MODEL_CANDIDATE_SETTINGS] = settingsJson.encodeToString(globalModelOrder(primary))
    this[MODEL_SELECTION_REVISION] = revision + 1L
}
