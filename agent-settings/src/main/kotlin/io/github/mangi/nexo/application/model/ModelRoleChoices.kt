package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.catalogCapabilities
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.model.isMagpieModelCompatible
import io.github.mangi.nexo.data.model.modelCatalogSource
import io.github.mangi.nexo.data.repository.ModelHealthKey
import io.github.mangi.nexo.data.repository.ModelHealthRecord
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliability
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityKey
import io.github.zhh_lgtm.nexo.metrics.AgentCandidateReliabilityStats
import kotlin.math.roundToInt

data class FallbackProviderChoice(
    val provider: ProviderSetting,
    val models: List<Model>,
)

data class FallbackModelSelection(
    val provider: ProviderSetting,
    val model: Model,
)

enum class ModelRolePickerTarget(
    val keyPrefix: String,
    val entryRole: EntryTextModelRole? = null,
    val requiresVision: Boolean = false,
) {
    AUXILIARY("auxiliary"),
    VISION_FALLBACK("visionFallback", requiresVision = true),
    COMPACTION("compaction"),
    MEMORY("memory"),
    LEARNING("learning"),
    TRANSCRIPT("transcript"),
    NOTEBOOK(EntryTextModelRole.NOTEBOOK.keyPrefix, EntryTextModelRole.NOTEBOOK),
    APP_MANAGER(EntryTextModelRole.APP_MANAGER.keyPrefix, EntryTextModelRole.APP_MANAGER),
    FLOATING_ASSISTANT(EntryTextModelRole.FLOATING_ASSISTANT.keyPrefix, EntryTextModelRole.FLOATING_ASSISTANT),
}

data class CandidateModelRowUi(
    val binding: ModelCandidateBinding,
    val provider: ProviderSetting?,
    val model: Model?,
    val details: String,
    val stats: AgentCandidateReliabilityStats? = null,
) {
    val isStale: Boolean get() = provider == null || model == null
}

fun resolveUsableFallbackProviders(
    providers: List<ProviderSetting>,
    credentialReady: Map<String, Boolean>,
): List<FallbackProviderChoice> = providers
    .filter { provider ->
        provider.isEnabled && credentialReady[provider.id] == true
    }
    .mapNotNull { provider ->
        provider.models
            .filter { it.isEnabled && provider.isMagpieModelCompatible(it) }
            .sortedBy(Model::sortOrder)
            .takeIf(List<Model>::isNotEmpty)
            ?.let { FallbackProviderChoice(provider, it) }
    }

fun resolveCandidatePickerProviders(
    usableProviders: List<FallbackProviderChoice>,
    existingCandidates: List<ModelCandidateBinding>,
): List<FallbackProviderChoice> = usableProviders.mapNotNull { choice ->
    val selectedModelIds = existingCandidates
        .filter { it.providerId == choice.provider.id }
        .mapTo(mutableSetOf()) { it.modelId }
    choice.models
        .filter { it.isChatModel() && it.id !in selectedModelIds }
        .takeIf(List<Model>::isNotEmpty)
        ?.let { FallbackProviderChoice(choice.provider, it) }
}

fun candidateModelRows(
    candidates: List<ModelCandidateBinding>,
    providers: List<ProviderSetting>,
    providerCredentialState: Map<String, Boolean>,
    candidateReliability: Map<AgentCandidateReliabilityKey, AgentCandidateReliabilityStats>,
    modelHealth: Map<ModelHealthKey, ModelHealthRecord>,
): List<CandidateModelRowUi> =
    candidates.map { binding ->
        val provider = providers.firstOrNull { it.id == binding.providerId }
        val model = provider?.models?.firstOrNull { it.id == binding.modelId }
        val status = when {
            provider == null || model == null -> "模型已移除"
            !provider.isEnabled || !model.isEnabled || !binding.enabled -> "已停用"
            providerCredentialState[provider.id] == false -> "连接未配置"
            else -> null
        }
        val health = modelHealth[ModelHealthKey(binding.providerId, binding.modelId)]?.takeIf { it.wireModelId == model?.modelId }
        CandidateModelRowUi(
            binding = binding,
            provider = provider,
            model = model,
            details = model?.let { modelCatalogDetails(requireNotNull(provider).modelCatalogSource(it), it.catalogCapabilities(), modelHealthLabel(health), status) }
                ?: status.orEmpty(),
            stats = candidateReliability[AgentCandidateReliabilityKey(binding.providerId, binding.modelId)],
        )
    }

fun textRoleChoices(usableProviders: List<FallbackProviderChoice>): List<FallbackProviderChoice> =
    usableProviders.mapNotNull { choice ->
        choice.models.filter { it.isChatModel() }.takeIf(List<Model>::isNotEmpty)
            ?.let { FallbackProviderChoice(choice.provider, it) }
    }

fun List<FallbackProviderChoice>.chooseRole(modelId: String?, providerId: String?): FallbackModelSelection? =
    firstNotNullOfOrNull { choice ->
        if (providerId != null && choice.provider.id != providerId) return@firstNotNullOfOrNull null
        choice.models.firstOrNull { it.id == modelId }
            ?.let { FallbackModelSelection(choice.provider, it) }
    }

fun rolePickerChoices(
    target: ModelRolePickerTarget,
    textRoleProviders: List<FallbackProviderChoice>,
): List<FallbackProviderChoice> {
    val entryRole = target.entryRole
    return when {
        target.requiresVision -> textRoleProviders.mapNotNull { choice ->
            choice.models.filter(Model::supportsVision).takeIf(List<Model>::isNotEmpty)
                ?.let { FallbackProviderChoice(choice.provider, it) }
        }
        entryRole != null -> textRoleProviders.mapNotNull { choice ->
            choice.models.filter(entryRole::accepts).takeIf(List<Model>::isNotEmpty)
                ?.let { FallbackProviderChoice(choice.provider, it) }
        }
        else -> textRoleProviders
    }
}

fun selectedRole(
    target: ModelRolePickerTarget,
    modelRoleSettings: ModelRoleSettings,
    textRoleProviders: List<FallbackProviderChoice>,
): FallbackModelSelection? = when (target) {
    ModelRolePickerTarget.AUXILIARY -> textRoleProviders.chooseRole(modelRoleSettings.auxiliaryModelId, modelRoleSettings.auxiliaryProviderId)
    ModelRolePickerTarget.VISION_FALLBACK -> textRoleProviders.chooseRole(modelRoleSettings.visionFallbackModelId, modelRoleSettings.visionFallbackProviderId)
    ModelRolePickerTarget.COMPACTION -> textRoleProviders.chooseRole(modelRoleSettings.compactionModelId, modelRoleSettings.compactionProviderId)
    ModelRolePickerTarget.MEMORY -> textRoleProviders.chooseRole(modelRoleSettings.memoryModelId, modelRoleSettings.memoryProviderId)
    ModelRolePickerTarget.LEARNING -> textRoleProviders.chooseRole(modelRoleSettings.learningModelId, modelRoleSettings.learningProviderId)
    ModelRolePickerTarget.TRANSCRIPT -> textRoleProviders.chooseRole(modelRoleSettings.transcriptModelId, modelRoleSettings.transcriptProviderId)
    ModelRolePickerTarget.NOTEBOOK -> modelRoleSettings.entryBinding(EntryTextModelRole.NOTEBOOK)?.let { textRoleProviders.chooseRole(it.modelId, it.providerId) }
    ModelRolePickerTarget.APP_MANAGER -> modelRoleSettings.entryBinding(EntryTextModelRole.APP_MANAGER)?.let { textRoleProviders.chooseRole(it.modelId, it.providerId) }
    ModelRolePickerTarget.FLOATING_ASSISTANT -> modelRoleSettings.entryBinding(EntryTextModelRole.FLOATING_ASSISTANT)?.let { textRoleProviders.chooseRole(it.modelId, it.providerId) }
}

fun candidateContextWindowInputError(value: String): String? {
    val normalized = value.trim()
    if (normalized.isEmpty()) return null
    val parsed = normalized.toIntOrNull()
    return if (parsed != null && parsed in 1..ModelCandidateBinding.MAX_CONTEXT_WINDOW) {
        null
    } else {
        "最低上下文窗口必须是 1 到 10,000,000 之间的整数"
    }
}

fun AgentCandidateReliabilityStats.reliabilitySummary(): String? {
    if (sampleCount == 0) return null
    val details = buildList {
        add("30 天 $sampleCount 次")
        successRate?.let { add("成功率 ${(it * 100).roundToInt()}%") }
        medianTotalMs?.let { add("中位 ${it.latencyLabel()}") }
        priceCoverage?.let { coverage ->
            val priced = "价格覆盖 ${(coverage * 100).roundToInt()}%"
            if (costs.isEmpty()) add(priced) else add(
                "$priced · " + costs.joinToString(" + ") { cost ->
                    "${cost.amount.stripTrailingZeros().toPlainString()} ${cost.currency}"
                },
            )
        }
    }
    val prefix = if (dataSufficient) ""
    else "样本不足（$sampleCount/${AgentCandidateReliability.MINIMUM_SAMPLES}）· "
    return prefix + details.joinToString(" · ")
}

private fun Long.latencyLabel(): String =
    if (this < 1_000) "${this}ms" else "${(this / 100.0).roundToInt() / 10.0}s"
