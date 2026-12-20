package io.github.mangi.nexo.data.model

import kotlinx.serialization.Serializable

enum class ModelPool { CHAT, BACKGROUND, SUBAGENT }

/** Absent pools inherit the existing global order. An explicit empty pool disables alternates. */
@Serializable
data class ModelFallbackSettings(
    val enabled: Boolean = false,
    /** Model.id, resolved against the currently configured providers. */
    val modelId: String? = null,
    /** Optional provider guard for model IDs that are duplicated across providers. */
    val providerId: String? = null,
    val maxAttemptsPerRun: Int = 1,
    val defaultPool: List<ModelCandidateBinding>? = null,
    val chatPool: List<ModelCandidateBinding>? = null,
    val backgroundPool: List<ModelCandidateBinding>? = null,
    val subagentPool: List<ModelCandidateBinding>? = null,
) {
    fun pool(group: ModelPool): List<ModelCandidateBinding>? = when (group) {
        ModelPool.CHAT -> chatPool
        ModelPool.BACKGROUND -> backgroundPool
        ModelPool.SUBAGENT -> subagentPool
    } ?: defaultPool

    private fun clean(pool: List<ModelCandidateBinding>?) = pool?.let {
        ModelCandidateSettings(globalOrder = true, candidates = it).normalized().candidates
    }

    fun normalized(): ModelFallbackSettings = copy(
        modelId = modelId?.trim()?.takeIf(String::isNotEmpty),
        providerId = providerId?.trim()?.takeIf(String::isNotEmpty),
        maxAttemptsPerRun = maxAttemptsPerRun.coerceAtLeast(0),
        defaultPool = clean(defaultPool),
        chatPool = clean(chatPool),
        backgroundPool = clean(backgroundPool),
        subagentPool = clean(subagentPool),
    )
}
