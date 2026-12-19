package io.github.mangi.nexo.data.model

import kotlinx.serialization.Serializable

@Serializable
data class ModelRoleBinding(
    val modelId: String,
    val providerId: String? = null,
)

enum class ModelRolePurpose {
    MEMORY,
    LEARNING,
    TRANSCRIPT,
}

/** Independent entrance overrides: neither role inherits the auxiliary model. */
enum class EntryTextModelRole(val keyPrefix: String, val requiresTools: Boolean) {
    NOTEBOOK("notebook", false),
    APP_MANAGER("appManager", true),
    FLOATING_ASSISTANT("floatingAssistant", false),
    ;

    val modelKey: String get() = "${keyPrefix}ModelId"
    val providerKey: String get() = "${keyPrefix}ProviderId"

    fun accepts(model: Model): Boolean = model.isEnabled && model.isChatModel() &&
        (!requiresTools || model.supportsTools)
}

/**
 * Global model-role bindings. A compaction binding may inherit the auxiliary model; when neither
 * is set, the active chat model continues to be used.
 */
@Serializable
data class ModelRoleSettings(
    /** Model.id for the shared auxiliary role, resolved against configured providers. */
    val auxiliaryModelId: String? = null,
    val auxiliaryProviderId: String? = null,
    /** Optional compaction override. Unset inherits the auxiliary role and then the chat model. */
    val compactionModelId: String? = null,
    val compactionProviderId: String? = null,
    /** Optional per-purpose overrides; unset inherits the shared auxiliary binding. */
    val memoryModelId: String? = null,
    val memoryProviderId: String? = null,
    val learningModelId: String? = null,
    val learningProviderId: String? = null,
    val transcriptModelId: String? = null,
    val transcriptProviderId: String? = null,
    val promptOptimizationModelId: String? = null,
    val promptOptimizationProviderId: String? = null,
    val longMessageOptimizationEnabled: Boolean = true,
    val longMessageOptimizationThreshold: Int = DEFAULT_LONG_MESSAGE_THRESHOLD,
    /** Unset or unavailable entrance overrides use the normal global default. */
    val notebookModelId: String? = null,
    val notebookProviderId: String? = null,
    val appManagerModelId: String? = null,
    val appManagerProviderId: String? = null,
    val floatingAssistantModelId: String? = null,
    val floatingAssistantProviderId: String? = null,
    val floatingAssistantEffort: String? = null,
    /** Explicit vision-capable fallback model used when the primary model lacks vision. */
    val visionFallbackModelId: String? = null,
    val visionFallbackProviderId: String? = null,
    /** Optional preferred installed local voice model id (ASR/TTS) for the local voice role. */
    val localVoiceModelId: String? = null,
) {
    fun entryBinding(role: EntryTextModelRole): ModelRoleBinding? = when (role) {
        EntryTextModelRole.NOTEBOOK -> notebookModelId?.let { ModelRoleBinding(it, notebookProviderId) }
        EntryTextModelRole.APP_MANAGER -> appManagerModelId?.let { ModelRoleBinding(it, appManagerProviderId) }
        EntryTextModelRole.FLOATING_ASSISTANT -> floatingAssistantModelId?.let { ModelRoleBinding(it, floatingAssistantProviderId) }
    }

    fun normalized(): ModelRoleSettings = copy(
        auxiliaryModelId = auxiliaryModelId.normalizedId(),
        auxiliaryProviderId = auxiliaryProviderId.normalizedId(),
        compactionModelId = compactionModelId.normalizedId(),
        compactionProviderId = compactionProviderId.normalizedId(),
        memoryModelId = memoryModelId.normalizedId(),
        memoryProviderId = memoryProviderId.normalizedId(),
        learningModelId = learningModelId.normalizedId(),
        learningProviderId = learningProviderId.normalizedId(),
        transcriptModelId = transcriptModelId.normalizedId(),
        transcriptProviderId = transcriptProviderId.normalizedId(),
        promptOptimizationModelId = promptOptimizationModelId.normalizedId(),
        promptOptimizationProviderId = promptOptimizationProviderId.normalizedId(),
        longMessageOptimizationThreshold = longMessageOptimizationThreshold.coerceIn(
            MIN_LONG_MESSAGE_THRESHOLD,
            MAX_LONG_MESSAGE_THRESHOLD,
        ),
        notebookModelId = notebookModelId.normalizedId(),
        notebookProviderId = notebookProviderId.normalizedId(),
        appManagerModelId = appManagerModelId.normalizedId(),
        appManagerProviderId = appManagerProviderId.normalizedId(),
        floatingAssistantModelId = floatingAssistantModelId.normalizedId(),
        floatingAssistantProviderId = floatingAssistantProviderId.normalizedId(),
        floatingAssistantEffort = ReasoningEffort.fromWireValue(floatingAssistantEffort)?.wireValue,
        visionFallbackModelId = visionFallbackModelId.normalizedId(),
        visionFallbackProviderId = visionFallbackProviderId.normalizedId(),
        localVoiceModelId = localVoiceModelId.normalizedId(),
    ).let { value ->
        // A provider guard without a model cannot select anything and would create a misleading
        // "configured" state in settings.
        value.copy(
            auxiliaryProviderId = value.auxiliaryProviderId.takeIf { value.auxiliaryModelId != null },
            compactionProviderId = value.compactionProviderId.takeIf { value.compactionModelId != null },
            memoryProviderId = value.memoryProviderId.takeIf { value.memoryModelId != null },
            learningProviderId = value.learningProviderId.takeIf { value.learningModelId != null },
            transcriptProviderId = value.transcriptProviderId.takeIf { value.transcriptModelId != null },
            promptOptimizationProviderId = value.promptOptimizationProviderId.takeIf { value.promptOptimizationModelId != null },
            notebookProviderId = value.notebookProviderId.takeIf { value.notebookModelId != null },
            appManagerProviderId = value.appManagerProviderId.takeIf { value.appManagerModelId != null },
            floatingAssistantProviderId = value.floatingAssistantProviderId.takeIf { value.floatingAssistantModelId != null },
            visionFallbackProviderId = value.visionFallbackProviderId.takeIf { value.visionFallbackModelId != null },
        )
    }

    private fun String?.normalizedId(): String? = this?.trim()?.takeIf(String::isNotEmpty)

    companion object {
        const val DEFAULT_LONG_MESSAGE_THRESHOLD = 1_600
        const val MIN_LONG_MESSAGE_THRESHOLD = 256
        const val MAX_LONG_MESSAGE_THRESHOLD = 8_000
    }
}
