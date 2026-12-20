package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.Model
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Match both stored identities under the write lock. A stale row must never fall back to another wire ID. */
suspend fun ProviderStore<*>.cleanLocalModels(
    providerId: String,
    expectedWireIds: Map<String, String>,
    delete: Boolean,
    failedOnly: Boolean = false,
): List<Model> = withContext(Dispatchers.IO) {
    if (expectedWireIds.isEmpty()) return@withContext emptyList()
    val result = mutationMutex.withLock {
        val existing = requireNotNull(providerById(providerId)) { "PROVIDER_NOT_FOUND" }.models
        val context = preferences.applicationContext()
        val health = ProviderConnectionHealthStore
        if (failedOnly) health.observe(context)
        val matched = existing.filter { row ->
            expectedWireIds[row.id] == row.modelId && (!failedOnly ||
                health.modelRecords.value[ModelHealthKey(providerId, row.id)]?.let {
                    !it.verified && it.wireModelId == row.modelId
                } == true)
        }
        if (matched.isEmpty()) return@withLock emptyList()
        val ids = matched.mapTo(mutableSetOf()) { it.id }
        val next = if (delete) existing.filterNot { it.id in ids }
        else existing.map { if (it.id in ids) it.copy(isEnabled = false) else it }
        if (existing != next) replaceModelsLocked(providerId, next)
        if (delete) preferences.pruneRemovedModelBindings(providerId, ids)
        ids.forEach { health.clearModel(context, providerId, it) }
        if (delete) matched else next.filter { it.id in ids }
    }
    if (result.isNotEmpty()) repairSelection()
    result
}
