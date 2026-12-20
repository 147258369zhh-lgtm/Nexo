package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ModelCandidateRejection
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelCandidateSelector
import io.github.mangi.nexo.agent.model.ModelCandidateSource
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelPool
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRolePurpose
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.migrateGlobalModelOrder
import io.github.mangi.nexo.data.model.selectedOrFirstModel
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord

enum class ModelRole {
    PRIMARY_CHAT,
    BACKGROUND_LIGHT,
    VISION_FALLBACK,
    LOCAL_VOICE,
    FALLBACK_CHAIN,
}

enum class BackgroundLightSubtask {
    GENERAL,
    TITLE_GENERATION,
    ARCHIVE_CLASSIFICATION,
    COMPACTION,
    MEMORY,
    LEARNING,
    TRANSCRIPT,
    ;

    companion object {
        fun fromPurpose(purpose: ModelRolePurpose): BackgroundLightSubtask = when (purpose) {
            ModelRolePurpose.MEMORY -> MEMORY
            ModelRolePurpose.LEARNING -> LEARNING
            ModelRolePurpose.TRANSCRIPT -> TRANSCRIPT
        }
    }
}

data class ResolvedModelTarget(
    val provider: ProviderSetting,
    val model: Model,
    val source: String,
    val fromGlobalOrder: Boolean = false,
) {
    val providerId: String get() = provider.id
    val modelId: String get() = model.id
    val wireModelId: String get() = model.modelId
    val displayLabel: String get() = "${provider.name} / ${model.displayName.ifBlank { model.modelId }}"
}

data class LocalVoiceBinding(
    val preferredVoiceModelId: String? = null,
    val preferredVoiceRecord: LocalModelRecord? = null,
    val asrModelId: String? = null,
    val asrRecord: LocalModelRecord? = null,
    val ttsModelId: String? = null,
    val ttsRecord: LocalModelRecord? = null,
    val asrEnabledLocal: Boolean = false,
    val ttsEnabledLocal: Boolean = false,
) {
    val asrReady: Boolean get() = asrRecord != null
    val ttsReady: Boolean get() = ttsRecord != null
    val isReady: Boolean get() = preferredVoiceRecord != null || asrReady || ttsReady
    val summaryLabel: String
        get() = buildList {
            preferredVoiceRecord?.let { add(it.displayName) }
            asrRecord?.takeIf { it.id != preferredVoiceRecord?.id }?.let { add("识别：${it.displayName}") }
            ttsRecord?.takeIf { it.id != preferredVoiceRecord?.id }?.let { add("播报：${it.displayName}") }
        }.joinToString(" · ")
}

data class FallbackChainEntry(
    val binding: ModelCandidateBinding,
    val target: ResolvedModelTarget?,
    val eligible: Boolean,
    val rejectionReason: String? = null,
    val supportsTools: Boolean = target?.model?.supportsTools == true,
    val supportsVision: Boolean = target?.model?.supportsVision == true,
    val contextWindow: Int? = target?.model?.effectiveContextWindow,
)

data class ModelRoleRouteRequest(
    val role: ModelRole = ModelRole.PRIMARY_CHAT,
    val purpose: ModelCandidatePurpose = ModelCandidatePurpose.CHAT,
    val estimatedInputTokens: Int = 0,
    val requiredTools: Boolean = false,
    val requiredVision: Boolean = false,
    val pinnedTarget: ResolvedModelTarget? = null,
    val backgroundSubtask: BackgroundLightSubtask = BackgroundLightSubtask.GENERAL,
    val scopedCompactionBinding: ModelRoleBinding? = null,
)

data class ModelRoleResolution(
    val role: ModelRole,
    val target: ResolvedModelTarget?,
    val rejections: List<ModelCandidateRejection> = emptyList(),
    val reason: String? = null,
)

data class ModelRoleRoutingTable(
    val primaryChat: ResolvedModelTarget? = null,
    val backgroundLight: ResolvedModelTarget? = null,
    val visionFallback: ResolvedModelTarget? = null,
    val localVoice: LocalVoiceBinding = LocalVoiceBinding(),
    val fallbackChain: List<FallbackChainEntry> = emptyList(),
    val effectiveCandidateSettings: ModelCandidateSettings = ModelCandidateSettings(globalOrder = true),
) {
    val eligibleFallbacks: List<ResolvedModelTarget>
        get() = fallbackChain.mapNotNull { entry -> entry.target.takeIf { entry.eligible } }
}

/**
 * Pure 5-role routing engine shared by Settings, Chat, Meeting, Tasks, and Runtime.
 * All projections are deterministic and free of Android/DataStore/Room dependencies.
 */
object ModelRoleRouter {

    fun buildRoutingTable(
        providers: List<ProviderSetting>,
        candidateSettings: ModelCandidateSettings = ModelCandidateSettings(globalOrder = true),
        roleSettings: ModelRoleSettings = ModelRoleSettings(),
        legacySelectedProviderId: String? = null,
        legacySelectedModelId: String? = null,
        fallbackSettings: ModelFallbackSettings = ModelFallbackSettings(),
        speechSettings: SpeechSettings = SpeechSettings(),
        localModels: List<LocalModelRecord> = emptyList(),
        credentialReady: Map<String, Boolean>? = null,
    ): ModelRoleRoutingTable {
        val normalizedRoles = roleSettings.normalized()
        val effectiveOrder = normalizeCandidateOrder(
            candidateSettings, legacySelectedProviderId, legacySelectedModelId, fallbackSettings,
        )
        val fallbackChain = effectiveOrder.candidates.map { evaluateChainBinding(it, providers, credentialReady) }
        val primaryChat = fallbackChain.firstOrNull { it.eligible }?.target
            ?: findUsableChatModel(providers, legacySelectedModelId, legacySelectedProviderId, credentialReady)
                ?.copy(source = "legacy_selection", fromGlobalOrder = false)
            ?: findFirstUsableChatModel(providers, credentialReady)
        return ModelRoleRoutingTable(
            primaryChat = primaryChat,
            backgroundLight = resolveBackgroundLight(
                providers, normalizedRoles, primaryChat, BackgroundLightSubtask.GENERAL, null, credentialReady,
            ),
            visionFallback = resolveVisionFallbackTarget(providers, normalizedRoles, fallbackChain, credentialReady),
            localVoice = projectLocalVoice(speechSettings, normalizedRoles, localModels),
            fallbackChain = fallbackChain,
            effectiveCandidateSettings = effectiveOrder,
        )
    }

    // An unconfigured role may inherit chat. A configured but unavailable role
    // must not silently change the cost or provider of a background request.
    fun inheritsPrimary(
        settings: ModelRoleSettings,
        subtask: BackgroundLightSubtask,
        scopedCompactionBinding: ModelRoleBinding? = null,
    ): Boolean = settings.auxiliaryModelId.isNullOrBlank() && when (subtask) {
        BackgroundLightSubtask.COMPACTION -> settings.compactionModelId.isNullOrBlank() && scopedCompactionBinding == null
        BackgroundLightSubtask.MEMORY -> settings.memoryModelId.isNullOrBlank()
        BackgroundLightSubtask.LEARNING -> settings.learningModelId.isNullOrBlank()
        BackgroundLightSubtask.TRANSCRIPT -> settings.transcriptModelId.isNullOrBlank()
        else -> true
    }

    fun resolveBackgroundLight(
        providers: List<ProviderSetting>,
        roleSettings: ModelRoleSettings,
        primary: ResolvedModelTarget?,
        subtask: BackgroundLightSubtask = BackgroundLightSubtask.GENERAL,
        scopedCompactionBinding: ModelRoleBinding? = null,
        credentialReady: Map<String, Boolean>? = null,
    ): ResolvedModelTarget? {
        val normalized = roleSettings.normalized()
        if (subtask == BackgroundLightSubtask.COMPACTION && scopedCompactionBinding != null) {
            findUsableChatModel(providers, scopedCompactionBinding.modelId, scopedCompactionBinding.providerId, credentialReady)
                ?.let { return it.copy(source = "scoped_compaction", fromGlobalOrder = false) }
        }
        val explicit = when (subtask) {
            BackgroundLightSubtask.COMPACTION -> normalized.compactionModelId to normalized.compactionProviderId
            BackgroundLightSubtask.MEMORY -> normalized.memoryModelId to normalized.memoryProviderId
            BackgroundLightSubtask.LEARNING -> normalized.learningModelId to normalized.learningProviderId
            BackgroundLightSubtask.TRANSCRIPT -> normalized.transcriptModelId to normalized.transcriptProviderId
            else -> null to null
        }
        if (explicit.first != null) {
            findUsableChatModel(providers, explicit.first, explicit.second, credentialReady)?.let {
                return it.copy(source = "subtask_${subtask.name.lowercase()}", fromGlobalOrder = false)
            }
        }
        normalized.auxiliaryModelId?.let { auxId ->
            findUsableChatModel(providers, auxId, normalized.auxiliaryProviderId, credentialReady)?.let {
                return it.copy(source = "auxiliary", fromGlobalOrder = false)
            }
        }
        return if (inheritsPrimary(normalized, subtask, scopedCompactionBinding)) primary?.copy(source = "primary_fallback") else null
    }

    fun resolveBackgroundPool(
        providers: List<ProviderSetting>,
        candidateSettings: ModelCandidateSettings,
        fallbackSettings: ModelFallbackSettings,
        credentialReady: Map<String, Boolean>? = null,
    ): ResolvedModelTarget? {
        val candidates = fallbackSettings.pool(ModelPool.BACKGROUND) ?: candidateSettings.candidates
        return candidates.firstNotNullOfOrNull { binding ->
            val entry = evaluateChainBinding(binding, providers, credentialReady)
            entry.target.takeIf { entry.eligible && !ModelConfig.isEmbeddedTextProvider(binding.providerId) }
        }
    }

    fun resolveRoute(
        table: ModelRoleRoutingTable,
        providers: List<ProviderSetting>,
        roleSettings: ModelRoleSettings,
        request: ModelRoleRouteRequest,
        buildConfig: (ProviderSetting, Model) -> ModelConfig,
        credentialReady: Map<String, Boolean>? = null,
    ): ModelRoleResolution {
        val roles = roleSettings.normalized()
        return when (request.role) {
            ModelRole.BACKGROUND_LIGHT -> {
                val target = resolveBackgroundLight(
                    providers, roles, request.pinnedTarget ?: table.primaryChat,
                    request.backgroundSubtask, request.scopedCompactionBinding, credentialReady,
                )
                ModelRoleResolution(ModelRole.BACKGROUND_LIGHT, target, reason = if (target == null) "unavailable" else null)
            }
            ModelRole.LOCAL_VOICE -> ModelRoleResolution(
                ModelRole.LOCAL_VOICE, null, reason = if (table.localVoice.isReady) null else "local_voice_unavailable",
            )
            ModelRole.VISION_FALLBACK -> resolveVisionRoute(
                table, providers, roles, request.copy(requiredVision = true), buildConfig, credentialReady,
            )
            ModelRole.FALLBACK_CHAIN -> resolveFallbackChainRoute(table, request, buildConfig)
            ModelRole.PRIMARY_CHAT -> resolvePrimaryChatRoute(table, providers, roles, request, buildConfig, credentialReady)
        }
    }

    fun filterFallbackChain(
        table: ModelRoleRoutingTable,
        exclude: ResolvedModelTarget? = null,
        afterGlobalHead: Boolean = false,
        request: ModelCandidateRouteRequest = ModelCandidateRouteRequest(estimatedInputTokens = 0),
        buildConfig: (ProviderSetting, Model) -> ModelConfig,
    ): List<ResolvedModelTarget> {
        val sliced = if (afterGlobalHead && exclude != null) {
            val idx = table.fallbackChain.indexOfFirst {
                it.binding.providerId == exclude.providerId &&
                    (it.binding.modelId == exclude.modelId || it.target?.wireModelId == exclude.wireModelId)
            }
            if (idx < 0) return emptyList()
            table.fallbackChain.drop(idx + 1)
        } else table.fallbackChain
        val seen = linkedSetOf<Triple<String, String, String>>()
        return buildList {
            for (entry in sliced) {
                val target = entry.target?.takeIf { entry.eligible } ?: continue
                if (exclude != null && target.providerId == exclude.providerId &&
                    (target.modelId == exclude.modelId || target.wireModelId == exclude.wireModelId)
                ) continue
                val config = buildConfig(target.provider, target.model)
                val rejection = ModelCandidateSelector.capabilityRejection(
                    config,
                    request.copy(
                        requiredTools = request.requiredTools || entry.binding.requiredTools,
                        requiredVision = request.requiredVision || entry.binding.requiredVision,
                    ),
                    entry.binding.minimumContextWindow,
                )
                if (rejection == null && seen.add(Triple(config.providerId, config.baseUrl, config.model))) add(target)
            }
        }
    }

    private fun resolvePrimaryChatRoute(
        table: ModelRoleRoutingTable,
        providers: List<ProviderSetting>,
        roleSettings: ModelRoleSettings,
        request: ModelRoleRouteRequest,
        buildConfig: (ProviderSetting, Model) -> ModelConfig,
        credentialReady: Map<String, Boolean>?,
    ): ModelRoleResolution {
        val rejections = mutableListOf<ModelCandidateRejection>()
        val candidateReq = request.toCandidateRequest()
        val initial = request.pinnedTarget ?: table.primaryChat
        if (initial != null) {
            val reason = ModelCandidateSelector.capabilityRejection(buildConfig(initial.provider, initial.model), candidateReq)
            if (reason == null) return ModelRoleResolution(ModelRole.PRIMARY_CHAT, initial)
            rejections += ModelCandidateRejection(initial.providerId, initial.modelId, ModelCandidateSource.PRIMARY, reason)
            if (request.requiredVision && reason == "vision_required") {
                val vision = resolveVisionRoute(table, providers, roleSettings, request, buildConfig, credentialReady)
                return ModelRoleResolution(
                    ModelRole.PRIMARY_CHAT,
                    vision.target,
                    rejections + vision.rejections,
                    reason = if (vision.target == null) "vision_required" else null,
                )
            }
        }
        val chain = resolveFallbackChainRoute(table, request, buildConfig)
        return ModelRoleResolution(
            ModelRole.PRIMARY_CHAT,
            chain.target,
            rejections + chain.rejections,
            reason = if (chain.target == null) (if (request.requiredVision) "vision_required" else chain.reason ?: "unavailable") else null,
        )
    }

    private fun resolveVisionRoute(
        table: ModelRoleRoutingTable,
        providers: List<ProviderSetting>,
        roleSettings: ModelRoleSettings,
        request: ModelRoleRouteRequest,
        buildConfig: (ProviderSetting, Model) -> ModelConfig,
        credentialReady: Map<String, Boolean>?,
    ): ModelRoleResolution {
        val rejections = mutableListOf<ModelCandidateRejection>()
        val candidateReq = request.toCandidateRequest(forceVision = true)
        roleSettings.visionFallbackModelId?.let { modelId ->
            val explicit = findUsableChatModel(providers, modelId, roleSettings.visionFallbackProviderId, credentialReady)
            if (explicit != null) {
                val reason = ModelCandidateSelector.capabilityRejection(buildConfig(explicit.provider, explicit.model), candidateReq)
                if (reason == null) {
                    return ModelRoleResolution(ModelRole.VISION_FALLBACK, explicit.copy(source = "vision_explicit", fromGlobalOrder = false))
                }
                rejections += ModelCandidateRejection(explicit.providerId, explicit.modelId, ModelCandidateSource.FALLBACK, reason)
            } else {
                rejections += ModelCandidateRejection(roleSettings.visionFallbackProviderId.orEmpty(), modelId, ModelCandidateSource.FALLBACK, "unavailable")
            }
        }
        val fromChain = scanChain(table.fallbackChain, candidateReq, buildConfig, rejections)
        return ModelRoleResolution(
            ModelRole.VISION_FALLBACK,
            fromChain?.copy(source = "vision_chain", fromGlobalOrder = true),
            rejections,
            reason = if (fromChain == null) "vision_required" else null,
        )
    }

    private fun resolveFallbackChainRoute(
        table: ModelRoleRoutingTable,
        request: ModelRoleRouteRequest,
        buildConfig: (ProviderSetting, Model) -> ModelConfig,
    ): ModelRoleResolution {
        val rejections = mutableListOf<ModelCandidateRejection>()
        val selected = scanChain(table.fallbackChain, request.toCandidateRequest(), buildConfig, rejections)
        return ModelRoleResolution(
            ModelRole.FALLBACK_CHAIN,
            selected,
            rejections,
            reason = if (selected == null) rejections.lastOrNull()?.reason ?: "unavailable" else null,
        )
    }

    private fun scanChain(
        chain: List<FallbackChainEntry>,
        request: ModelCandidateRouteRequest,
        buildConfig: (ProviderSetting, Model) -> ModelConfig,
        rejections: MutableList<ModelCandidateRejection>,
    ): ResolvedModelTarget? {
        for (entry in chain) {
            val target = entry.target
            if (!entry.eligible || target == null) {
                rejections += ModelCandidateRejection(
                    entry.binding.providerId, entry.binding.modelId,
                    ModelCandidateSource.USER_CANDIDATE, entry.rejectionReason ?: "unavailable",
                )
                continue
            }
            val reason = ModelCandidateSelector.capabilityRejection(
                buildConfig(target.provider, target.model),
                request.copy(
                    requiredTools = request.requiredTools || entry.binding.requiredTools,
                    requiredVision = request.requiredVision || entry.binding.requiredVision,
                ),
                entry.binding.minimumContextWindow,
            )
            if (reason == null) return target
            rejections += ModelCandidateRejection(target.providerId, target.modelId, ModelCandidateSource.USER_CANDIDATE, reason)
        }
        return null
    }

    private fun normalizeCandidateOrder(
        candidateSettings: ModelCandidateSettings,
        legacySelectedProviderId: String?,
        legacySelectedModelId: String?,
        fallbackSettings: ModelFallbackSettings,
    ): ModelCandidateSettings {
        val normalizedFallback = fallbackSettings.normalized()
        val legacyPrimary = ModelCandidateBinding(legacySelectedProviderId.orEmpty(), legacySelectedModelId.orEmpty()).normalized()
        val legacyBackup = normalizedFallback.takeIf { it.enabled && !it.modelId.isNullOrBlank() }
            ?.let { ModelCandidateBinding(it.providerId.orEmpty(), it.modelId.orEmpty()).normalized() }
        if (!candidateSettings.globalOrder) {
            return migrateGlobalModelOrder(candidateSettings, legacyPrimary, legacyBackup, automationEnabled = false)
        }
        val normalized = candidateSettings.normalized()
        return if (normalized.candidates.isNotEmpty()) normalized
        else ModelCandidateSettings(globalOrder = true, candidates = listOfNotNull(legacyPrimary, legacyBackup)).normalized()
    }

    private fun evaluateChainBinding(
        binding: ModelCandidateBinding,
        providers: List<ProviderSetting>,
        credentialReady: Map<String, Boolean>?,
    ): FallbackChainEntry {
        if (!binding.enabled) return FallbackChainEntry(binding, null, false, "disabled")
        val provider = providers.firstOrNull { it.id == binding.providerId }
        val model = provider?.models?.firstOrNull { it.id == binding.modelId }
        return when {
            provider == null || model == null -> FallbackChainEntry(binding, null, false, "unavailable")
            !provider.isEnabled || !model.isEnabled -> FallbackChainEntry(binding, null, false, "disabled")
            !isProviderUsable(provider, credentialReady) -> FallbackChainEntry(binding, null, false, "unauthorized")
            provider.chatSelectionIssue(model) != null -> FallbackChainEntry(binding, null, false, "unavailable")
            else -> FallbackChainEntry(binding, ResolvedModelTarget(provider, model, "fallback_chain", true), true, null)
        }
    }

    private fun resolveVisionFallbackTarget(
        providers: List<ProviderSetting>,
        roleSettings: ModelRoleSettings,
        fallbackChain: List<FallbackChainEntry>,
        credentialReady: Map<String, Boolean>?,
    ): ResolvedModelTarget? {
        roleSettings.visionFallbackModelId?.let { modelId ->
            findUsableChatModel(providers, modelId, roleSettings.visionFallbackProviderId, credentialReady)
                ?.takeIf { it.model.supportsVision }
                ?.let { return it.copy(source = "vision_explicit", fromGlobalOrder = false) }
        }
        return fallbackChain.firstOrNull { it.eligible && it.supportsVision }?.target
            ?.copy(source = "vision_chain", fromGlobalOrder = true)
    }

    private fun projectLocalVoice(
        speechSettings: SpeechSettings,
        roleSettings: ModelRoleSettings,
        localModels: List<LocalModelRecord>,
    ): LocalVoiceBinding {
        val byId = localModels.associateBy { it.id }
        val preferredId = roleSettings.localVoiceModelId
        val asrId = speechSettings.localAsrModelId.trim().takeIf(String::isNotEmpty)
        val ttsId = speechSettings.localTtsModelId.trim().takeIf(String::isNotEmpty)
        return LocalVoiceBinding(
            preferredVoiceModelId = preferredId,
            preferredVoiceRecord = preferredId?.let(byId::get)?.takeIf(::isLocalSpeechRecord),
            asrModelId = asrId,
            asrRecord = asrId?.let(byId::get)?.takeIf(::isLocalAsrRecord),
            ttsModelId = ttsId,
            ttsRecord = ttsId?.let(byId::get)?.takeIf(::isLocalTtsRecord),
            asrEnabledLocal = speechSettings.asr == AsrProvider.LOCAL,
            ttsEnabledLocal = speechSettings.tts == TtsProvider.LOCAL,
        )
    }

    fun findUsableChatModel(
        providers: List<ProviderSetting>,
        modelId: String?,
        providerId: String? = null,
        credentialReady: Map<String, Boolean>? = null,
    ): ResolvedModelTarget? {
        val id = modelId?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val targetProviderId = providerId?.trim()?.takeIf(String::isNotEmpty)
        for (provider in providers) {
            if (targetProviderId != null && provider.id != targetProviderId) continue
            if (!isProviderUsable(provider, credentialReady)) continue
            val model = provider.models.firstOrNull { it.id == id && provider.chatSelectionIssue(it) == null } ?: continue
            return ResolvedModelTarget(provider, model, source = "explicit")
        }
        return null
    }

    private fun findFirstUsableChatModel(
        providers: List<ProviderSetting>,
        credentialReady: Map<String, Boolean>?,
    ): ResolvedModelTarget? = providers.asSequence()
        .sortedBy(ProviderSetting::sortOrder)
        .filter { isProviderUsable(it, credentialReady) }
        .mapNotNull { provider ->
            provider.selectedOrFirstModel(null)
                ?.takeIf { provider.chatSelectionIssue(it) == null }
                ?.let { ResolvedModelTarget(provider, it, source = "first_usable") }
        }
        .firstOrNull()

    private fun isProviderUsable(provider: ProviderSetting, credentialReady: Map<String, Boolean>?): Boolean =
        provider.isEnabled && (credentialReady?.let { it[provider.id] == true } ?: provider.hasUsableConnection())

    private fun ModelRoleRouteRequest.toCandidateRequest(forceVision: Boolean = false) = ModelCandidateRouteRequest(
        purpose = purpose,
        estimatedInputTokens = estimatedInputTokens,
        requiredTools = requiredTools,
        requiredVision = forceVision || requiredVision,
    )

    fun isLocalAsrRecord(record: LocalModelRecord): Boolean =
        record.inputModalities.any { it.equals("audio", true) } && record.outputModalities.any { it.equals("text", true) }

    internal fun isLocalTtsRecord(record: LocalModelRecord): Boolean =
        record.inputModalities.any { it.equals("text", true) } && record.outputModalities.any { it.equals("audio", true) }

    fun isLocalSpeechRecord(record: LocalModelRecord): Boolean =
        isLocalAsrRecord(record) || isLocalTtsRecord(record)
}
