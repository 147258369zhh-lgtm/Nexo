package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.ModelCandidateRouteDecision
import io.github.mangi.nexo.agent.model.ModelCandidateRouteOption
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelCandidateSelector
import io.github.mangi.nexo.agent.model.ModelCandidateSource
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.ModelRoleRouter
import io.github.mangi.nexo.application.model.ResolvedModelTarget
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelFallbackSettings
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ModelRoleBinding
import io.github.mangi.nexo.data.model.ModelRolePurpose
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.enabledModel
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.runtimeProviderType
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.provider.ReasoningCapabilityResolver

enum class ModelRoleSource { COMPACTION, AUXILIARY }

data class ResolvedModelRole(
    val provider: ProviderSetting,
    val model: Model,
    val source: ModelRoleSource,
)

/** Resolves a request from a single selection snapshot. The host supplies local policy and account state. */
open class RuntimeModelRouting(
    private val compactionEnabled: () -> Boolean,
    private val subagentsEnabled: () -> Boolean,
    private val oauthReady: (ProviderSetting) -> Boolean,
) {
    protected fun isReady(provider: ProviderSetting): Boolean =
        provider.hasUsableConnection() && (!ProviderAuthModes.isOAuth(provider.authMode) || oauthReady(provider))

    fun credentialReadyMap(providers: List<ProviderSetting>): Map<String, Boolean> =
        providers.associate { it.id to isReady(it) }

    fun resolvePromptOptimizationConfig(
        settings: ModelRoleSettings,
        providers: List<ProviderSetting>,
    ): ModelConfig? =
        providers.filter(::isReady).enabledModel(settings.promptOptimizationModelId, settings.promptOptimizationProviderId)
            ?.let { buildRuntimeConfig(it.provider, it.model) }

    fun resolveEntryTextModel(
        role: EntryTextModelRole,
        binding: ModelRoleBinding,
        providers: List<ProviderSetting>,
    ): ProviderModel? = providers.enabledModel(binding.modelId, binding.providerId)
        ?.takeIf { role.accepts(it.model) }

    fun resolveCompactionRole(
        settings: ModelRoleSettings,
        providers: List<ProviderSetting>,
        scopedBinding: ModelRoleBinding? = null,
    ): ResolvedModelRole? = ModelRoleRouter.resolveBackgroundLight(
        providers, settings, primary = null, BackgroundLightSubtask.COMPACTION, scopedBinding,
    )?.let { resolved ->
        ResolvedModelRole(
            resolved.provider,
            resolved.model,
            if (resolved.source == "auxiliary") ModelRoleSource.AUXILIARY else ModelRoleSource.COMPACTION,
        )
    }

    fun resolveModelRoleRuntimeConfig(
        purpose: ModelRolePurpose,
        settings: ModelRoleSettings,
        providers: List<ProviderSetting>,
        primary: ModelConfig,
        credentialReady: Map<String, Boolean>? = null,
    ): ModelConfig = ModelRoleRouter.resolveBackgroundLight(
        providers, settings, primary = null, BackgroundLightSubtask.fromPurpose(purpose), credentialReady = credentialReady,
    )?.let { buildRuntimeConfig(it.provider, it.model) } ?: primary.takeIf {
        ModelRoleRouter.inheritsPrimary(settings, BackgroundLightSubtask.fromPurpose(purpose))
    } ?: throw io.github.mangi.nexo.agent.model.AgentModelFailure(
        "AUXILIARY_MODEL_UNAVAILABLE", false, "配置的辅助模型不可用，已暂停本次辅助任务。",
    )

    protected fun routeChat(
        primary: ModelConfig, primaryModelId: String, requirements: ModelCandidateRouteRequest,
        pinned: Boolean, contextWindowLimit: Int?, providers: List<ProviderSetting>,
        settings: ModelCandidateSettings, roles: ModelRoleSettings,
    ): ModelCandidateRouteDecision {
        val credReady = credentialReadyMap(providers)
        val primaryOption = ModelCandidateRouteOption(
            primary.providerId, primaryModelId.ifBlank { primary.model },
            primary.copy(fromGlobalModelOrder = !pinned), ModelCandidateSource.PRIMARY,
            authorized = credReady[primary.providerId] ?: !ProviderAuthModes.isOAuth(primary.authMode),
        )
        val visionOption = if (requirements.requiredVision && roles.visionFallbackModelId != null) {
            ModelRoleRouter.findUsableChatModel(providers, roles.visionFallbackModelId, roles.visionFallbackProviderId, credReady)?.let { t ->
                ModelCandidateRouteOption(t.providerId, t.modelId, routedCandidateConfig(primary, t.provider, t.model), ModelCandidateSource.FALLBACK, true)
            }
        } else null
        val chain = globalOptions(primary, providers, settings, credReady)
        val ordered = buildList {
            if (pinned || chain.isEmpty()) { add(primaryOption); visionOption?.let(::add); addAll(chain) }
            else {
                val headIdx = chain.indexOfFirst { it.enabled && it.authorized }.takeIf { it >= 0 } ?: 0
                addAll(chain.take(headIdx + 1)); visionOption?.let(::add); addAll(chain.drop(headIdx + 1))
            }
        }.map { option ->
            val config = option.config
            if (config != null && contextWindowLimit != null) option.copy(config = config.copy(
                contextWindow = config.knownContextWindow?.let { minOf(it, contextWindowLimit) } ?: contextWindowLimit,
            )) else option
        }
        return ModelCandidateSelector.selectInOrder(ordered, requirements)
    }

    internal fun globalOptions(
        primary: ModelConfig, providers: List<ProviderSetting>,
        settings: ModelCandidateSettings, credentialReady: Map<String, Boolean>,
    ): List<ModelCandidateRouteOption> = settings.candidates.map { binding ->
        val resolved = providers.enabledModel(binding.modelId, binding.providerId)
        val authorized = resolved != null && credentialReady[resolved.provider.id] == true
        ModelCandidateRouteOption(
            binding.providerId, binding.modelId,
            resolved?.let { routedCandidateConfig(primary, it.provider, it.model).copy(fromGlobalModelOrder = true) },
            ModelCandidateSource.USER_CANDIDATE, authorized, binding.enabled,
            requiredTools = binding.requiredTools, requiredVision = binding.requiredVision,
            minimumContextWindow = binding.minimumContextWindow,
        )
    }

    protected fun orderedFallbacks(
        primary: ModelConfig, requirements: ModelCandidateRouteRequest, providers: List<ProviderSetting>,
        candidates: ModelCandidateSettings, roles: ModelRoleSettings, fallback: ModelFallbackSettings,
        legacyProviderId: String?, legacyModelId: String?,
    ): List<ModelConfig> {
        val table = ModelRoleRouter.buildRoutingTable(
            providers = providers, candidateSettings = candidates, roleSettings = roles,
            legacySelectedProviderId = legacyProviderId, legacySelectedModelId = legacyModelId,
            fallbackSettings = fallback, credentialReady = credentialReadyMap(providers),
        )
        val matched = providers.firstOrNull { it.id == primary.providerId }
        val exclude = matched?.models?.firstOrNull { it.modelId == primary.model }?.let {
            ResolvedModelTarget(matched, it, source = "primary", fromGlobalOrder = primary.fromGlobalModelOrder)
        }
        return ModelRoleRouter.filterFallbackChain(table, exclude, primary.fromGlobalModelOrder, requirements) { p, m ->
            routedCandidateConfig(primary, p, m).copy(fromGlobalModelOrder = true)
        }.map { routedCandidateConfig(primary, it.provider, it.model).copy(fromGlobalModelOrder = true) }
    }

    internal fun routedCandidateConfig(
        primary: ModelConfig, provider: ProviderSetting, model: Model,
    ): ModelConfig {
        val base = buildRuntimeConfig(provider, model)
        val effort = base.reasoningCapabilities?.normalize(primary.effectiveReasoningEffort) ?: base.effectiveReasoningEffort
        return base.copy(
            terminalTools = primary.terminalTools, browserTools = primary.browserTools,
            deviceDirectTools = primary.deviceDirectTools, deviceSensitiveReadTools = primary.deviceSensitiveReadTools,
            deviceSensitiveActionTools = primary.deviceSensitiveActionTools, subagentTools = primary.subagentTools,
            thinkingEnabled = effort.enablesReasoning, reasoningEffort = effort,
            autoCompactionEnabled = primary.autoCompactionEnabled,
        )
    }

    fun buildRuntimeConfig(provider: ProviderSetting, model: Model): ModelConfig {
        val systemPrompt = provider.systemPrompt.orEmpty().trim()
        val sourceType = ProviderSourceRegistry.resolve(provider)
        val profile = ProviderConnectionProfile.forAuthMode(provider.authMode)
        val endpointMode = profile?.endpointMode ?: provider.endpointMode()
        val reasoningCapabilities = reasoningCapabilities(provider, model)
        return ModelConfig(
            providerId = provider.id,
            providerName = provider.name,
            providerType = profile?.providerType ?: provider.runtimeProviderType,
            providerSourceType = sourceType,
            baseUrl = profile?.baseUrl ?: provider.baseUrl.trim(),
            apiKey = provider.apiKey.trim().takeIf { provider.authMode == ProviderAuthModes.API_KEY }.orEmpty(),
            authMode = provider.authMode,
            allowInsecureHttp = provider.allowInsecureHttp,
            model = model.modelId.trim(),
            modelDisplayName = model.displayName.trim(),
            contextWindow = model.effectiveContextWindow,
            autoCompactionEnabled = compactionEnabled(),
            subagentTools = subagentsEnabled(),
            systemPrompt = systemPrompt,
            anthropicVersion = (provider as? AnthropicProviderSetting)?.anthropicVersion ?: AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION,
            openAiEndpointMode = endpointMode,
            geminiEndpointMode = (provider as? GeminiProviderSetting)?.geminiEndpointMode.orEmpty(),
            hostedWebSearchEnabled = provider.hostedWebSearchEnabled,
            supportsTools = model.supportsTools,
            supportsStructuredOutput = model.structuredOutput == true,
            supportsImageInput = model.supportsVision,
            thinkingEnabled = reasoningCapabilities != null,
            reasoningEffort = reasoningCapabilities?.let { ReasoningEffort.DEFAULT } ?: ReasoningEffort.OFF,
            reasoningCapabilities = reasoningCapabilities,
            customHeaders = provider.customHeaders + model.customHeaders,
            customBody = provider.customBody + model.customBody,
        )
    }

    fun reasoningCapabilities(provider: ProviderSetting, model: Model): ModelReasoningCapabilities? {
        if (provider is GeminiProviderSetting) {
            if (model.reasoningOverride == false) return null
            if (model.reasoningOverride == true) return model.reasoningCapabilitiesOverride
                ?: GeminiModelCapabilities.reasoningCapabilities(model.modelId)
                ?: ModelReasoningCapabilities()
            if (model.reasoning == false) return null
            return model.reasoningCapabilities ?: GeminiModelCapabilities.reasoningCapabilities(model.modelId)
        }
        val sourceType = ProviderSourceRegistry.resolve(provider)
        val inferOpenAiCatalog = sourceType == io.github.mangi.nexo.data.model.ProviderSourceTypes.CUSTOM &&
            provider.endpointMode() == OpenAiEndpointMode.RESPONSES
        return ReasoningCapabilityResolver.resolve(
            sourceType = if (inferOpenAiCatalog) {
                io.github.mangi.nexo.data.model.ProviderSourceTypes.OPENAI
            } else {
                sourceType
            },
            model = model,
            inferExactCatalogModel = inferOpenAiCatalog,
        )
    }

    private fun ProviderSetting.endpointMode(): String = when (this) {
        is OpenAiCompatibleProviderSetting -> endpointMode
        is CustomProviderSetting -> endpointMode
        is AnthropicProviderSetting, is GeminiProviderSetting -> ""
    }
}
