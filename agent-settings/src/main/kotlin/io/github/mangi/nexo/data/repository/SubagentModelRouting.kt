package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelCandidateRouteOption
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelCandidateSelector
import io.github.mangi.nexo.agent.model.ModelCandidateSource
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidatePurpose
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.SubagentProfileBinding
import io.github.mangi.nexo.data.model.SubagentSettings
import io.github.mangi.nexo.data.model.chatSelectionIssue
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.selectedOrFirstModel

fun RuntimeModelRouting.resolveSubagentRuntimeConfig(
    primaryConfig: ModelConfig,
    settings: SubagentSettings,
    providers: List<ProviderSetting>,
    profileName: String,
    explicitProviderId: String? = null,
    explicitModelId: String? = null,
    explicitReasoningEffort: ReasoningEffort? = null,
    allowCandidateRouting: Boolean = false,
    candidatePurpose: ModelCandidatePurpose = ModelCandidatePurpose.SUBAGENT,
    requiresTools: Boolean = true,
    requiresVision: Boolean = false,
    /** 调用方已知的本次请求输入估算；确实拿不到时保持 0，不伪造。 */
    estimatedInputTokens: Int = 0,
    candidateSettings: ModelCandidateSettings = ModelCandidateSettings(),
    fallbackSettings: ModelFallbackSettings = ModelFallbackSettings(),
    useBuiltinDefaults: Boolean = true,
    defaultMaxTools: Int = RuntimeLimitsProvider.current().subagentDefaultMaxTools,
): ResolvedSubagentConfig {
    val normalizedProfile = profileName.trim().lowercase()
    val builtinProfile = SubagentProfile.BUILTIN_PROFILES.takeIf { useBuiltinDefaults }.orEmpty()
        .firstOrNull { it.name == normalizedProfile }
    val profileBinding = settings.profiles[normalizedProfile]
    val fallbackReasons = mutableListOf<String>()
    val ready = credentialReadyMap(providers)
    val usable = providers.filter { ready[it.id] == true }
    val attempts = buildList {
        if (!explicitProviderId.isNullOrBlank() || !explicitModelId.isNullOrBlank()) {
            add(
                ModelAttempt(
                    source = SubagentConfigSource.EXPLICIT,
                    providerId = explicitProviderId?.trim()?.takeIf(String::isNotEmpty),
                    modelId = explicitModelId?.trim()?.takeIf(String::isNotEmpty),
                ),
            )
        }
        if ((!candidateSettings.globalOrder || candidatePurpose == ModelCandidatePurpose.SUBAGENT) &&
            (!profileBinding?.providerId.isNullOrBlank() || !profileBinding?.modelId.isNullOrBlank())) {
            add(
                ModelAttempt(
                    source = SubagentConfigSource.PROFILE,
                    providerId = profileBinding?.providerId?.trim()?.takeIf(String::isNotEmpty),
                    modelId = profileBinding?.modelId?.trim()?.takeIf(String::isNotEmpty),
                ),
            )
        }
        if ((!candidateSettings.globalOrder || candidatePurpose == ModelCandidatePurpose.SUBAGENT) &&
            !settings.modelId.isNullOrBlank()) {
            add(
                ModelAttempt(
                    source = SubagentConfigSource.GLOBAL,
                    modelId = settings.modelId?.trim()?.takeIf(String::isNotEmpty),
                ),
            )
        }
    }

    var selected: SelectedModel? = null
    val requirements = ModelCandidateRouteRequest(candidatePurpose, estimatedInputTokens, requiresTools, requiresVision)
    for (attempt in attempts) {
        val resolved = findEnabledModel(usable, attempt)
        if (resolved != null) {
            val rejection = if (candidateSettings.globalOrder) ModelCandidateSelector.capabilityRejection(
                buildRuntimeConfig(resolved.provider, resolved.model), requirements,
            ) else null
            if (rejection == null) {
                selected = resolved
                break
            }
            fallbackReasons += "${attempt.source.wireValue}: ${rejection.subagentLabel()}"
        } else fallbackReasons += attempt.unavailableReason()
    }
    var modelSource = selected?.attempt?.source ?: SubagentConfigSource.PRIMARY
    var base = selected?.let { buildRuntimeConfig(it.provider, it.model) } ?: primaryConfig
    val parentUnavailable = ready[primaryConfig.providerId] == false ||
        ModelCandidateSelector.capabilityRejection(primaryConfig, requirements) != null
    if (candidateSettings.globalOrder && selected == null &&
        (candidatePurpose != ModelCandidatePurpose.SUBAGENT || parentUnavailable)) {
        val decision = ModelCandidateSelector.selectInOrder(
            globalOptions(primaryConfig, providers, candidateSettings, ready), requirements,
        )
        fallbackReasons += decision.rejections.map { "${it.providerId}/${it.modelId} ${it.reason.subagentLabel()}" }
        val routed = decision.selected?.config
        if (routed != null) {
            base = routed
            modelSource = SubagentConfigSource.CANDIDATE
        } else if (candidateSettings.candidates.isNotEmpty()) {
            error("${candidatePurpose.routingSubjectLabel()}没有满足要求的已配置模型：${fallbackReasons.joinToString("；")}")
        } else {
            // An unmigrated empty configuration must not send the placeholder OpenAI config.
            val configured = usable.any { it.id == primaryConfig.providerId && it.hasUsableConnection() &&
                it.models.any { model -> it.chatSelectionIssue(model) == null && model.modelId == primaryConfig.model } }
            val rejection = ModelCandidateSelector.capabilityRejection(primaryConfig, requirements)
            check(configured && rejection == null) {
                "${candidatePurpose.routingSubjectLabel()}没有满足要求的已配置模型：${rejection?.subagentLabel().orEmpty()}"
            }
        }
    }
    // Compatibility for legacy snapshots; runtime settings are migrated to the shared order.
    val candidateRoutingEnabled = !candidateSettings.globalOrder && allowCandidateRouting &&
        (candidateSettings.enabled || candidatePurpose == ModelCandidatePurpose.AUTOMATION) &&
        candidateRoutingGate(candidatePurpose, profileBinding, settings)
    // External primary configurations may be provided outside the app catalog. OAuth still requires a bound account.
    val baseReady = ready[base.providerId] ?: !ProviderAuthModes.isOAuth(base.authMode)
    if (candidateRoutingEnabled) {
        val primaryOption = ModelCandidateRouteOption(
            providerId = base.providerId,
            modelId = selected?.model?.id ?: primaryConfig.model,
            config = base,
            source = ModelCandidateSource.PRIMARY,
            authorized = baseReady,
        )
        val decision = ModelCandidateSelector.select(
            primary = primaryOption,
            candidates = buildCandidateRouteOptions(
                primary = primaryConfig,
                settings = candidateSettings,
                fallback = fallbackSettings,
                providers = usable,
                purpose = candidatePurpose,
            ),
            request = ModelCandidateRouteRequest(
                purpose = candidatePurpose,
                estimatedInputTokens = estimatedInputTokens,
                requiredTools = requiresTools,
                requiredVision = requiresVision,
            ),
        )
        val routed = decision.selected ?: throw IllegalStateException(
            "${candidatePurpose.routingSubjectLabel()}无合格候选模型，已取消启动：" + decision.rejections
                .joinToString("；") { rejection ->
                    "${rejection.providerId}/${rejection.modelId} ${rejection.reason.subagentLabel()}"
                },
        )
        if (routed.source != ModelCandidateSource.PRIMARY) {
            base = requireNotNull(routed.config) { "候选模型不可用" }
            modelSource = SubagentConfigSource.CANDIDATE
        }
    } else {
        // 未启用候选路由时，所选模型（显式/Profile/全局/主会话）仍需在写出 Runtime 前
        // 通过同一个能力判定。图片无法像工具那样安全降级，因此必须提前失败关闭。
        check(baseReady) { "PRIMARY_MODEL_UNAVAILABLE" }
        val visionRejection = ModelCandidateSelector.capabilityRejection(
            config = base,
            request = ModelCandidateRouteRequest(
                purpose = candidatePurpose,
                estimatedInputTokens = estimatedInputTokens,
                requiredTools = false,
                requiredVision = requiresVision,
            ),
        )
        if (visionRejection != null) {
            throw IllegalStateException(
                "${candidatePurpose.routingSubjectLabel()}所选模型 ${base.providerId}/${base.model} " +
                    "${visionRejection.subagentLabel()}，已取消启动",
            )
        }
    }

    return applyProfile(
        primaryConfig, base, modelSource, profileBinding, normalizedProfile, builtinProfile,
        explicitReasoningEffort, settings, fallbackReasons,
        unlimitedSubagentTools = candidatePurpose == ModelCandidatePurpose.SUBAGENT && defaultMaxTools == 0,
    )
}

private fun applyProfile(
    primaryConfig: ModelConfig,
    base: ModelConfig,
    modelSource: SubagentConfigSource,
    profileBinding: SubagentProfileBinding?,
    normalizedProfile: String,
    builtinProfile: SubagentProfile?,
    explicitReasoningEffort: ReasoningEffort?,
    settings: SubagentSettings,
    fallbackReasons: MutableList<String>,
    unlimitedSubagentTools: Boolean,
): ResolvedSubagentConfig {
    val reasoningAttempts = buildList {
        explicitReasoningEffort?.let { add(SubagentConfigSource.EXPLICIT to it) }
        val profileReasoning = profileBinding?.reasoningEffort
        if (!profileReasoning.isNullOrBlank()) {
            val resolved = ReasoningEffort.fromWireValue(profileReasoning)
            if (resolved == null) {
                fallbackReasons += "Profile $normalizedProfile 的思考强度 $profileReasoning 无法识别"
            } else {
                add(SubagentConfigSource.PROFILE to resolved)
            }
        }
        val globalReasoning = settings.reasoningEffort
        if (!globalReasoning.isNullOrBlank()) {
            val resolved = ReasoningEffort.fromWireValue(globalReasoning)
            if (resolved == null) {
                fallbackReasons += "全局思考强度 $globalReasoning 无法识别"
            } else {
                add(SubagentConfigSource.GLOBAL to resolved)
            }
        }
    }
    val reasoningSelection = reasoningAttempts.firstOrNull()
    val requestedEffort = reasoningSelection?.second
    val normalizedEffort = normalizeReasoningEffort(base, requestedEffort)
    if (requestedEffort != null && normalizedEffort != requestedEffort) {
        fallbackReasons += "思考强度 ${requestedEffort.wireValue} 不受当前模型支持，已调整为 ${normalizedEffort.wireValue}"
    }
    val reasoningSource = when {
        reasoningSelection != null -> reasoningSelection.first
        else -> SubagentConfigSource.PRIMARY
    }
    val contextWindowOverride = (profileBinding?.contextWindow ?: builtinProfile?.defaultContextWindow)?.let { requested ->
        if (requested > 0) {
            requested
        } else {
            fallbackReasons += "Profile $normalizedProfile 的上下文预算必须大于 0"
            null
        }
    }
    // Catalog windows are metadata until the user configures a model. Subagent negotiation
    // still needs that metadata as a hard ceiling so a Profile cannot claim a larger window.
    val baseContextWindow = base.knownContextWindow ?: base.contextWindow
    val negotiatedContextWindow = when {
        contextWindowOverride == null -> base.contextWindow
        baseContextWindow == null -> contextWindowOverride
        else -> minOf(baseContextWindow, contextWindowOverride)
    }
    val presetLimit = builtinProfile?.defaultMaxToolCalls?.takeUnless { unlimitedSubagentTools }
    val maxToolCalls = (profileBinding?.maxToolCalls ?: presetLimit)?.let { requested ->
        if (requested > 0) {
            requested
        } else {
            fallbackReasons += "Profile $normalizedProfile 的工具调用预算必须大于 0"
            null
        }
    }
    val config = base.copy(
        contextWindow = negotiatedContextWindow,
        terminalTools = primaryConfig.terminalTools,
        browserTools = primaryConfig.browserTools,
        deviceDirectTools = primaryConfig.deviceDirectTools,
        deviceSensitiveReadTools = primaryConfig.deviceSensitiveReadTools,
        deviceSensitiveActionTools = primaryConfig.deviceSensitiveActionTools,
        subagentTools = false,
        thinkingEnabled = normalizedEffort.enablesReasoning,
        reasoningEffort = normalizedEffort,
        autoCompactionEnabled = primaryConfig.autoCompactionEnabled,
        supportsSearchSuggestions = false,
    )
    return ResolvedSubagentConfig(
        config = config,
        modelSource = modelSource,
        reasoningSource = reasoningSource,
        fallbackReason = fallbackReasons
            .distinct()
            .takeIf(List<String>::isNotEmpty)
            ?.joinToString("；")
            ?.take(1_000),
        toolsOverride = profileBinding?.tools
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.distinct(),
        disallowedTools = profileBinding?.disallowedTools
            .orEmpty()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet(),
        maxToolCalls = maxToolCalls,
    )
}

private data class ModelAttempt(
    val source: SubagentConfigSource,
    val providerId: String? = null,
    val modelId: String? = null,
) {
    fun unavailableReason(): String {
        val target = when {
            providerId != null && modelId != null -> "provider=$providerId, model=$modelId"
            providerId != null -> "provider=$providerId"
            else -> "model=$modelId"
        }
        val label = when (source) {
            SubagentConfigSource.EXPLICIT -> "显式指定"
            SubagentConfigSource.PROFILE -> "Profile 绑定"
            SubagentConfigSource.GLOBAL -> "全局默认"
            SubagentConfigSource.CANDIDATE -> "候选路由"
            SubagentConfigSource.PRIMARY -> "主会话"
        }
        return "$label 的模型不可用（$target）"
    }
}

private fun String.subagentLabel(): String = when (this) {
    "disabled" -> "已停用"
    "unauthorized" -> "未授权或连接不可用"
    "unavailable" -> "模型不可用"
    "purpose_mismatch" -> "用途不匹配"
    "tools_required" -> "不支持工具"
    "vision_required" -> "不支持视觉"
    "context_window_below_minimum" -> "上下文窗口不足"
    "input_exceeds_context" -> "输入超出上下文"
    else -> this
}

private fun ModelCandidatePurpose.routingSubjectLabel(): String = when (this) {
    ModelCandidatePurpose.MEETING -> "会议参与者"
    ModelCandidatePurpose.SUBAGENT -> "子 Agent"
    ModelCandidatePurpose.AUTOMATION -> "自动任务"
    else -> "模型候选路由"
}

/**
 * 会议与自动任务各自持有独立的持久开关，调用方已经通过 [allowCandidateRouting] 传入；
 * 子 Agent 继续沿用 Profile 覆盖或全局开关。
 */
private fun candidateRoutingGate(
    purpose: ModelCandidatePurpose,
    profileBinding: SubagentProfileBinding?,
    settings: SubagentSettings,
): Boolean = when (purpose) {
    ModelCandidatePurpose.MEETING, ModelCandidatePurpose.AUTOMATION -> true
    else -> profileBinding?.candidateRoutingEnabled ?: settings.candidateRoutingEnabled
}

private data class SelectedModel(
    val attempt: ModelAttempt,
    val provider: ProviderSetting,
    val model: Model,
)

private fun findEnabledModel(
    providers: List<ProviderSetting>,
    attempt: ModelAttempt,
): SelectedModel? {
    val providerId = attempt.providerId
    val modelId = attempt.modelId
    // 手工/Profile/全局绑定与候选、备用、会话选择共用同一凭据判定：
    // 没有可用凭据的服务商不能被显式绑定绕过。
    if (modelId != null) {
        for (provider in providers) {
            if (providerId != null && provider.id != providerId) continue
            val model = provider.models.firstOrNull {
                provider.chatSelectionIssue(it) == null && (it.id == modelId || it.modelId == modelId)
            } ?: continue
            return SelectedModel(
                attempt = attempt,
                provider = provider,
                model = model,
            )
        }
        return null
    }
    if (providerId == null) return null
    val provider = providers.firstOrNull { it.id == providerId } ?: return null
    val model = provider.selectedOrFirstModel(null)?.takeIf { provider.chatSelectionIssue(it) == null } ?: return null
    return SelectedModel(
        attempt = attempt,
        provider = provider,
        model = model,
    )
}

private fun normalizeReasoningEffort(
    config: ModelConfig,
    requested: ReasoningEffort?,
): ReasoningEffort {
    if (requested == null) return config.effectiveReasoningEffort
    val capabilities = config.reasoningCapabilities
    return when {
        capabilities != null -> capabilities.normalize(requested)
        requested == ReasoningEffort.OFF -> ReasoningEffort.OFF
        else -> config.effectiveReasoningEffort
    }
}

private fun RuntimeModelRouting.buildCandidateRouteOptions(
    primary: ModelConfig, settings: ModelCandidateSettings, fallback: ModelFallbackSettings,
    providers: List<ProviderSetting>, purpose: ModelCandidatePurpose,
): List<ModelCandidateRouteOption> = buildList {
    settings.candidates.filter { it.enabled && it.purpose.matches(purpose) }.forEach { binding ->
        val resolved = providers.enabledModel(binding.modelId, binding.providerId) ?: return@forEach
        add(ModelCandidateRouteOption(
            resolved.provider.id, resolved.model.id, routedCandidateConfig(primary, resolved.provider, resolved.model),
            ModelCandidateSource.USER_CANDIDATE, authorized = true, purpose = binding.purpose,
            requiredTools = binding.requiredTools, requiredVision = binding.requiredVision,
            minimumContextWindow = binding.minimumContextWindow, priority = binding.priority,
        ))
    }
    if (fallback.enabled && !fallback.modelId.isNullOrBlank()) {
        providers.enabledModel(fallback.modelId, fallback.providerId)?.let { resolved ->
            add(ModelCandidateRouteOption(
                resolved.provider.id, resolved.model.id, routedCandidateConfig(primary, resolved.provider, resolved.model),
                ModelCandidateSource.FALLBACK, authorized = true,
            ))
        }
    }
}

private fun ModelCandidatePurpose.matches(requested: ModelCandidatePurpose): Boolean =
    this == ModelCandidatePurpose.ALL || this == requested
