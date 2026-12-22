package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.model.isDedicatedOpenAiImageModel
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.PublicModelChannels
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("io.github.mangi.nexo.agent.model.AgentModelClient.ModelConfig")
data class ModelConfig(
    override val providerId: String = "",
    val providerName: String = "",
    override val providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
    override val providerSourceType: String = "",
    override val baseUrl: String,
    override val apiKey: String,
    override val model: String,
    override val modelDisplayName: String = "",
    val contextWindow: Int? = null,
    override val systemPrompt: String,
    val anthropicVersion: String = ProviderTypes.DEFAULT_ANTHROPIC_VERSION,
    override val openAiEndpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    val hostedWebSearchEnabled: Boolean = false,
    val supportsSearchSuggestions: Boolean = false,
    /**
     * Model configuration maps an unknown catalog capability to false before Runtime so
     * providers do not receive unsupported tool declarations. The default remains true for
     * older serialized Runtime payloads that predate explicit capability fields.
     */
    override val supportsTools: Boolean = true,
    /** Older runtime payloads remain readable; model-backed requests set this explicitly. */
    override val supportsImageInput: Boolean = true,
    override val terminalTools: Boolean = false,
    override val browserTools: Boolean = true,
    val deviceDirectTools: Boolean = true,
    val deviceSensitiveReadTools: Boolean = false,
    val deviceSensitiveActionTools: Boolean = false,
    val thinkingEnabled: Boolean = false,
    val reasoningEffort: ReasoningEffort? = null,
    val reasoningCapabilities: ModelReasoningCapabilities? = null,
    override val extraBodyJson: String = "",
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    override val autoCompactionEnabled: Boolean = DEFAULT_AUTO_COMPACTION,
    override val subagentTools: Boolean = DEFAULT_SUBAGENT_TOOLS,
    val authMode: String = ProviderAuthModes.API_KEY,
    val geminiEndpointMode: String = "",
    /** True if this run started in the shared order, not at a dedicated selection. */
    val fromGlobalModelOrder: Boolean = false,
    val supportsStructuredOutput: Boolean = false,
    val allowInsecureHttp: Boolean = false,
    /** Explicit per-run opt-in and authorization for cloud extraction of external documents. */
    @kotlinx.serialization.Transient val externalDocumentExtractionEnabled: Boolean = false,
    @kotlinx.serialization.Transient val externalDocumentCloudAuthorized: Boolean = false,
) : io.github.mangi.nexo.agent.prompt.PromptModel, ModelConfigurationInput {
    override val acceptsReasoningHistory: Boolean
        get() = providerType == ProviderTypes.OPENAI_COMPATIBLE && thinkingEnabled

    override val thinkingConflictsWithPrefill: Boolean
        get() = effectiveReasoningEffort.enablesReasoning &&
            (providerType == ProviderTypes.ANTHROPIC ||
                (providerType == ProviderTypes.OPENAI_COMPATIBLE && openAiEndpointMode == OpenAiEndpointMode.RESPONSES))

    override val isDeepSeekEndpoint: Boolean
        get() = baseUrl.contains("deepseek", ignoreCase = true) ||
            providerId.contains("deepseek", ignoreCase = true) || model.contains("deepseek", ignoreCase = true)

    override fun isEmbeddedLocalTextModel(): Boolean = isEmbeddedTextProvider(providerId)

    /** Remote preferences are readable by hooks outside the app's process. */
    fun forHookSnapshot(): ModelConfig = copy(
        baseUrl = "",
        apiKey = "",
        extraBodyJson = "",
        customHeaders = emptyList(),
        customBody = emptyList(),
    )

    override val usesHostedWebSearch: Boolean
        get() = hostedWebSearchEnabled && when (providerType) {
            ProviderTypes.OPENAI_COMPATIBLE -> openAiEndpointMode == OpenAiEndpointMode.RESPONSES
            ProviderTypes.GEMINI -> geminiEndpointMode == io.github.mangi.nexo.data.model.GeminiEndpointMode.AI_STUDIO &&
                supportsSearchSuggestions && GeminiModelCapabilities.supportsHostedSearch(model)
            else -> false
        }

    override val hostedWebSearchToolName: String
        get() = if (providerType == ProviderTypes.GEMINI) "google_search" else "web_search"

    val effectiveReasoningEffort: ReasoningEffort
        get() = reasoningEffort ?: ReasoningEffort.fromLegacy(thinkingEnabled)

    override val apiKeyAuthentication: Boolean get() = authMode == ProviderAuthModes.API_KEY
    override val accountAuthentication: Boolean get() = ProviderAuthModes.isOAuth(authMode)
    override val gatewayAuthentication: Boolean
        get() = openAiEndpointMode == OpenAiEndpointMode.MAGPIE_GATEWAY
    override val localOrPrivateEndpoint: Boolean get() = ProviderEndpoint.isLocalOrPrivate(baseUrl)
    override val dedicatedImageGenerationModel: Boolean get() = model.isDedicatedOpenAiImageModel()
    override val reasoningMandatory: Boolean get() = reasoningCapabilities?.mandatory == true
    override val reasoningDisabled: Boolean get() = effectiveReasoningEffort == ReasoningEffort.OFF

    /** Declared provider window; missing metadata uses the conservative compaction fallback. */
    override val knownContextWindow: Int?
        get() = contextWindow?.takeIf { it > 0 }

    fun validate() {
        if (PublicModelChannels.isPublic(providerId)) {
            val preset = PublicModelChannels.preset(providerId)
            require(providerType == ProviderTypes.OPENAI_COMPATIBLE && openAiEndpointMode == preset.endpointMode &&
                baseUrl == preset.baseUrl && apiKey == preset.apiKey && authMode == preset.authMode &&
                !allowInsecureHttp && customHeaders.isEmpty() && customBody.isEmpty() && extraBodyJson.isBlank()
            ) { "公共渠道仅允许使用预设地址、认证和请求参数" }
        }
        ModelConfigurationValidator.validate(this)
    }

    companion object {
        private val embeddedTextProviders = setOf(
            "nexo-local-model-runtime-builtin", "nexo-local-model-runtime-gguf", "nexo-local-model-runtime-mnn",
        )
        fun isEmbeddedTextProvider(id: String) = id in embeddedTextProviders
        const val DEFAULT_AUTO_COMPACTION = true
        const val DEFAULT_SUBAGENT_TOOLS = true
    }
}
