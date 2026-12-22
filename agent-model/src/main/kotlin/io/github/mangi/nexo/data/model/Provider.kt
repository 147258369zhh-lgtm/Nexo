package io.github.mangi.nexo.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface ProviderSetting {
    val id: String
    val name: String
    val baseUrl: String
    val sourceType: String
    val apiKey: String
    val authMode: String
    val isEnabled: Boolean
    val isBuiltIn: Boolean
    val sortOrder: Int
    val systemPrompt: String?
    val models: List<Model>
    val customHeaders: List<CustomHeader>
    val customBody: List<CustomBody>
    val createdAt: Long
    val hostedWebSearchEnabled: Boolean
        get() = false
    val allowInsecureHttp: Boolean
        get() = false
}

@Serializable
@SerialName(ProviderTypes.OPENAI_COMPATIBLE)
data class OpenAiCompatibleProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    override val hostedWebSearchEnabled: Boolean = false,
    override val authMode: String = ProviderAuthModes.API_KEY,
    override val allowInsecureHttp: Boolean = false,
) : ProviderSetting

@Serializable
@SerialName(ProviderTypes.ANTHROPIC)
data class AnthropicProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val anthropicVersion: String = DEFAULT_ANTHROPIC_VERSION,
    override val authMode: String = ProviderAuthModes.API_KEY,
    override val allowInsecureHttp: Boolean = false,
) : ProviderSetting {
    companion object {
        const val DEFAULT_ANTHROPIC_VERSION = ProviderTypes.DEFAULT_ANTHROPIC_VERSION
    }
}

@Serializable
@SerialName(ProviderTypes.GEMINI)
data class GeminiProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String = DEFAULT_BASE_URL,
    override val sourceType: String = ProviderSourceTypes.GEMINI,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    override val hostedWebSearchEnabled: Boolean = false,
    val geminiEndpointMode: String = GeminiEndpointMode.AI_STUDIO,
    override val allowInsecureHttp: Boolean = false,
) : ProviderSetting {
    override val authMode: String get() = ProviderAuthModes.API_KEY

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    }
}

@Serializable
@SerialName(ProviderTypes.CUSTOM)
data class CustomProviderSetting(
    override val id: String,
    override val name: String,
    override val baseUrl: String,
    override val sourceType: String = ProviderSourceTypes.CUSTOM,
    override val apiKey: String = "",
    override val isEnabled: Boolean = true,
    override val isBuiltIn: Boolean = false,
    override val sortOrder: Int = 0,
    override val systemPrompt: String? = null,
    override val models: List<Model> = emptyList(),
    override val customHeaders: List<CustomHeader> = emptyList(),
    override val customBody: List<CustomBody> = emptyList(),
    override val createdAt: Long = System.currentTimeMillis(),
    val endpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
    override val hostedWebSearchEnabled: Boolean = false,
    override val authMode: String = ProviderAuthModes.API_KEY,
    override val allowInsecureHttp: Boolean = false,
) : ProviderSetting

val ProviderSetting.runtimeProviderType: String
    get() = when (this) {
        is AnthropicProviderSetting -> ProviderTypes.ANTHROPIC
        is GeminiProviderSetting -> ProviderTypes.GEMINI
        is OpenAiCompatibleProviderSetting,
        is CustomProviderSetting -> ProviderTypes.OPENAI_COMPATIBLE
    }

val ProviderSetting.typeLabel: String
    get() = when (this) {
        is AnthropicProviderSetting -> "Anthropic Messages"
        is GeminiProviderSetting -> "Gemini Interactions"
        is OpenAiCompatibleProviderSetting -> "OpenAI-compatible"
        is CustomProviderSetting -> "Custom OpenAI-compatible"
    }

internal val ProviderSetting.displayApiKeySummary: String
    get() = when {
        apiKey.isBlank() -> "未填写"
        apiKey.length <= 8 -> "*".repeat(apiKey.length)
        else -> "${apiKey.take(4)}${"*".repeat(apiKey.length - 8)}${apiKey.takeLast(4)}"
    }

fun ProviderSetting.withModels(models: List<Model>): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(models = models)
        is AnthropicProviderSetting -> copy(models = models)
        is GeminiProviderSetting -> copy(models = models)
        is CustomProviderSetting -> copy(models = models)
    }

fun ProviderSetting.withSortOrder(sortOrder: Int): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(sortOrder = sortOrder)
        is AnthropicProviderSetting -> copy(sortOrder = sortOrder)
        is GeminiProviderSetting -> copy(sortOrder = sortOrder)
        is CustomProviderSetting -> copy(sortOrder = sortOrder)
    }

fun ProviderSetting.withId(id: String): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(id = id)
        is AnthropicProviderSetting -> copy(id = id)
        is GeminiProviderSetting -> copy(id = id)
        is CustomProviderSetting -> copy(id = id)
    }

fun ProviderSetting.withApiKey(apiKey: String): ProviderSetting =
    when (this) {
        is OpenAiCompatibleProviderSetting -> copy(apiKey = apiKey)
        is AnthropicProviderSetting -> copy(apiKey = apiKey)
        is GeminiProviderSetting -> copy(apiKey = apiKey)
        is CustomProviderSetting -> copy(apiKey = apiKey)
    }

/** Usable credentials are a transport property, not a display heuristic. */
fun ProviderSetting.hasUsableConnection(): Boolean {
    if (!isEnabled) return false
    if (id == io.github.mangi.nexo.data.provider.PublicModelChannels.KILO) {
        return authMode == ProviderAuthModes.API_KEY && apiKey.isBlank() &&
            baseUrl == io.github.mangi.nexo.data.provider.PublicModelChannels.preset(id).baseUrl
    }
    if (usesMagpieGateway) return true
    if (usesEmbeddedMagpie) return authMode == ProviderAuthModes.API_KEY &&
        EmbeddedMagpieConnection.validEndpoint(baseUrl) && EmbeddedMagpieConnection.validKey(apiKey.trim()) &&
        customHeaders.isEmpty() && customBody.isEmpty()
    if (ProviderAuthModes.isOAuth(authMode)) return true
    return apiKey.isNotBlank() || ProviderEndpoint.isLocalOrPrivate(baseUrl)
}

data class ProviderModel(val provider: ProviderSetting, val model: Model)

fun Model.isChatModel(): Boolean = !modelId.isDedicatedOpenAiImageModel() &&
    DedicatedMediaKind.fromId(modelId) == null &&
    (inputModalities.isEmpty() || inputModalities.any { it.equals(Model.TEXT_MODALITY, ignoreCase = true) }) &&
    (outputModalities.isEmpty() || outputModalities.any { it.equals(Model.TEXT_MODALITY, ignoreCase = true) })

/** 服务商具备传输凭据且与模型都启用时可用；绑定、回退与发送共用这一判定。 */
fun List<ProviderSetting>.enabledModel(
    modelId: String?,
    providerId: String? = null,
): ProviderModel? {
    modelId ?: return null
    for (provider in this) {
        if (providerId != null && provider.id != providerId) continue
        if (!provider.hasUsableConnection()) continue
        provider.models.firstOrNull { it.id == modelId && provider.chatSelectionIssue(it) == null }?.let { return ProviderModel(provider, it) }
    }
    return null
}

fun ProviderSetting.selectedOrFirstModel(modelId: String?): Model? =
    models.firstOrNull { it.id == modelId && it.isEnabled && it.isChatModel() && isMagpieModelCompatible(it) }
        ?: models.filter { it.isEnabled && it.isChatModel() && isMagpieModelCompatible(it) }.minByOrNull { it.sortOrder }
