package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord

data class UnavailableModelRef(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val displayName: String,
    val wireModelId: String,
    val failureMessage: String,
)

/**
 * Collects all models whose current health record matches [Model.modelId] (`wireModelId`) and
 * recorded a failed probe (`!verified`). Healthy, unchecked, or mismatched-wireId models are skipped.
 */
fun collectUnavailableModels(
    providers: List<ProviderSetting>,
    modelHealth: Map<ModelHealthKey, ModelHealthRecord>,
): List<UnavailableModelRef> = providers.flatMap { provider ->
    provider.models.mapNotNull { model ->
        val record = modelHealth[ModelHealthKey(provider.id, model.id)] ?: return@mapNotNull null
        if (record.wireModelId != model.modelId || record.verified) return@mapNotNull null
        UnavailableModelRef(
            providerId = provider.id,
            providerName = provider.name,
            modelId = model.id,
            displayName = model.displayName.ifBlank { model.modelId },
            wireModelId = model.modelId,
            failureMessage = record.message,
        )
    }
}

/**
 * Filters out deleted model refs and any orphaned/removed candidate bindings whose provider or model
 * no longer exists in [providers].
 */
fun pruneUnavailableAndStaleCandidates(
    candidates: List<ModelCandidateBinding>,
    providers: List<ProviderSetting>,
    removedRefs: Collection<UnavailableModelRef> = emptyList(),
): List<ModelCandidateBinding> {
    val removedKeys = removedRefs.mapTo(mutableSetOf()) { it.providerId to it.modelId }
    val validKeys = providers.flatMap { provider ->
        provider.models.map { model -> provider.id to model.id }
    }.toHashSet()
    return candidates.filter { binding ->
        val key = binding.providerId to binding.modelId
        key in validKeys && key !in removedKeys
    }
}

fun countStaleCandidates(
    candidates: List<ModelCandidateBinding>,
    providers: List<ProviderSetting>,
): Int {
    val validKeys = providers.flatMap { provider ->
        provider.models.map { model -> provider.id to model.id }
    }.toHashSet()
    return candidates.count { (it.providerId to it.modelId) !in validKeys }
}

fun unavailableProvidersSummary(refs: List<UnavailableModelRef>): String {
    if (refs.isEmpty()) return ""
    val grouped = refs.groupBy { it.providerName.ifBlank { it.providerId } }
        .entries
        .sortedByDescending { it.value.size }
    val preview = grouped.take(3).joinToString("、") { (name, items) -> "$name(${items.size})" }
    return if (grouped.size > 3) "$preview 等 ${grouped.size} 个服务商" else preview
}
