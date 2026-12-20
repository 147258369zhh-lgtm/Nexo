package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.runtimeProviderType

data class DraftEstimate(val summary: String, val tokens: Map<String, Int>)

/** Preview configuration deliberately omits credentials and the base URL. */
fun promptPreviewModel(provider: ProviderSetting?, model: Model?): ModelConfig = ModelConfig(
    providerId = provider?.id.orEmpty(), providerName = provider?.name.orEmpty(),
    providerType = provider?.runtimeProviderType ?: io.github.mangi.nexo.data.model.ProviderTypes.OPENAI_COMPATIBLE,
    providerSourceType = provider?.sourceType.orEmpty(),
    model = model?.modelId ?: "OpenAI", modelDisplayName = model?.displayName.orEmpty(),
    contextWindow = model?.effectiveContextWindow, systemPrompt = provider?.systemPrompt.orEmpty(),
    openAiEndpointMode = (provider as? OpenAiCompatibleProviderSetting)?.endpointMode ?: OpenAiEndpointMode.CHAT_COMPLETIONS,
    geminiEndpointMode = (provider as? GeminiProviderSetting)?.geminiEndpointMode.orEmpty(),
    supportsTools = model?.supportsTools ?: true, baseUrl = "", apiKey = "",
    reasoningEffort = io.github.mangi.nexo.data.model.ReasoningEffort.DEFAULT,
    reasoningCapabilities = model?.reasoningCapabilitiesOverride ?: model?.reasoningCapabilities,
)

fun previewModelForTarget(model: ModelConfig?, target: PromptTarget, title: () -> String): ModelConfig? =
    when {
        target.type == PromptScopeType.PROVIDER -> (model ?: ModelConfig(
            providerId = target.primaryId,
            providerName = title(),
            model = "",
            systemPrompt = "",
            baseUrl = "",
            apiKey = "",
        )).copy(providerId = target.primaryId, providerName = title())
        else -> model
    }
