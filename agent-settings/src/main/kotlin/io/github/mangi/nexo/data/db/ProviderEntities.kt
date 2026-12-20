package io.github.mangi.nexo.data.db

import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.provider.ProviderSourceResolver
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.repository.normalizeGatewayDisplayName
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

fun ProviderSetting.toEntity(apiKeyCiphertext: String = ""): ProviderEntity =
    ProviderEntity(
        id = id,
        type = storageType,
        name = name,
        baseUrl = baseUrl,
        apiKeyCiphertext = apiKeyCiphertext,
        authMode = authMode,
        isEnabled = isEnabled,
        isBuiltIn = isBuiltIn,
        sortOrder = sortOrder,
        systemPrompt = systemPrompt,
        customHeadersJson = ProviderJson.encodeHeaders(customHeaders),
        customBodyJson = ProviderJson.encodeBody(customBody),
        createdAt = createdAt,
        endpointMode = when (this) {
            is OpenAiCompatibleProviderSetting -> endpointMode
            is CustomProviderSetting -> endpointMode
            is AnthropicProviderSetting -> OpenAiEndpointMode.CHAT_COMPLETIONS
            is GeminiProviderSetting -> geminiEndpointMode
        },
        hostedWebSearchEnabled = hostedWebSearchEnabled,
        allowInsecureHttp = allowInsecureHttp,
        anthropicVersion = when (this) {
            is AnthropicProviderSetting -> anthropicVersion
            else -> AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION
        },
    )

internal fun ProviderSetting.toModelEntities(): List<ProviderModelEntity> =
    models.map { model -> model.toEntity(providerId = id) }

fun ProviderWithModels.toDomain(apiKey: String = ""): ProviderSetting {
    val domainModels = models
        .sortedBy { it.sortOrder }
        .map(ProviderModelEntity::toDomain)
    val sourceType = ProviderConnectionProfile.forAuthMode(provider.authMode)?.sourceType ?: ProviderSourceResolver.resolve(
        providerId = provider.id,
        baseUrl = provider.baseUrl,
        providerType = provider.type,
    )
    val displayName = normalizeGatewayDisplayName(
        id = provider.id,
        endpointMode = provider.endpointMode,
        rawName = provider.name,
    )
    return when (provider.type) {
        ProviderTypes.ANTHROPIC -> AnthropicProviderSetting(
            id = provider.id,
            name = displayName,
            baseUrl = provider.baseUrl,
            sourceType = sourceType,
            apiKey = apiKey.takeIf { provider.authMode == ProviderAuthModes.API_KEY }.orEmpty(),
            authMode = provider.authMode,
            allowInsecureHttp = provider.allowInsecureHttp,
            isEnabled = provider.isEnabled,
            isBuiltIn = provider.isBuiltIn,
            sortOrder = provider.sortOrder,
            systemPrompt = provider.systemPrompt,
            models = domainModels,
            customHeaders = ProviderJson.decodeHeaders(provider.customHeadersJson),
            customBody = ProviderJson.decodeBody(provider.customBodyJson),
            createdAt = provider.createdAt,
            anthropicVersion = provider.anthropicVersion.ifBlank {
                AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION
            },
        )

        ProviderTypes.GEMINI -> GeminiProviderSetting(
            geminiEndpointMode = provider.endpointMode,
            id = provider.id,
            name = displayName,
            baseUrl = provider.baseUrl,
            sourceType = sourceType,
            apiKey = apiKey.takeIf { provider.authMode == ProviderAuthModes.API_KEY }.orEmpty(),
            allowInsecureHttp = provider.allowInsecureHttp,
            isEnabled = provider.isEnabled,
            isBuiltIn = provider.isBuiltIn,
            sortOrder = provider.sortOrder,
            systemPrompt = provider.systemPrompt,
            models = domainModels,
            customHeaders = ProviderJson.decodeHeaders(provider.customHeadersJson),
            customBody = ProviderJson.decodeBody(provider.customBodyJson),
            createdAt = provider.createdAt,
            hostedWebSearchEnabled = provider.hostedWebSearchEnabled,
        )

        ProviderTypes.CUSTOM -> CustomProviderSetting(
            id = provider.id,
            name = displayName,
            baseUrl = provider.baseUrl,
            sourceType = sourceType,
            apiKey = apiKey.takeIf { provider.authMode == ProviderAuthModes.API_KEY }.orEmpty(),
            authMode = provider.authMode,
            allowInsecureHttp = provider.allowInsecureHttp,
            isEnabled = provider.isEnabled,
            isBuiltIn = provider.isBuiltIn,
            sortOrder = provider.sortOrder,
            systemPrompt = provider.systemPrompt,
            models = domainModels,
            customHeaders = ProviderJson.decodeHeaders(provider.customHeadersJson),
            customBody = ProviderJson.decodeBody(provider.customBodyJson),
            createdAt = provider.createdAt,
            endpointMode = provider.endpointMode.ifBlank { OpenAiEndpointMode.CHAT_COMPLETIONS },
            hostedWebSearchEnabled = provider.hostedWebSearchEnabled,
        )

        else -> OpenAiCompatibleProviderSetting(
            id = provider.id,
            name = displayName,
            baseUrl = provider.baseUrl,
            sourceType = sourceType,
            apiKey = apiKey.takeIf { provider.authMode == ProviderAuthModes.API_KEY }.orEmpty(),
            authMode = provider.authMode,
            allowInsecureHttp = provider.allowInsecureHttp,
            isEnabled = provider.isEnabled,
            isBuiltIn = provider.isBuiltIn,
            sortOrder = provider.sortOrder,
            systemPrompt = provider.systemPrompt,
            models = domainModels,
            customHeaders = ProviderJson.decodeHeaders(provider.customHeadersJson),
            customBody = ProviderJson.decodeBody(provider.customBodyJson),
            createdAt = provider.createdAt,
            endpointMode = provider.endpointMode.ifBlank { OpenAiEndpointMode.CHAT_COMPLETIONS },
            hostedWebSearchEnabled = provider.hostedWebSearchEnabled,
        )
    }
}

private val ProviderSetting.storageType: String
    get() = when (this) {
        is OpenAiCompatibleProviderSetting -> ProviderTypes.OPENAI_COMPATIBLE
        is AnthropicProviderSetting -> ProviderTypes.ANTHROPIC
        is GeminiProviderSetting -> ProviderTypes.GEMINI
        is CustomProviderSetting -> ProviderTypes.CUSTOM
    }

private fun Model.toEntity(providerId: String): ProviderModelEntity =
    ProviderModelEntity(
        id = id,
        providerId = providerId,
        modelId = modelId,
        displayName = displayName,
        isEnabled = isEnabled,
        isBuiltIn = isBuiltIn,
        sortOrder = sortOrder,
        ownedBy = ownedBy,
        contextWindow = contextWindow,
        contextWindowOverride = contextWindowOverride,
        inputModalitiesJson = ProviderJson.encodeStrings(inputModalities),
        outputModalitiesJson = ProviderJson.encodeStrings(outputModalities),
        attachment = attachment,
        toolCall = toolCall,
        tryUnknownCapabilities = tryUnknownCapabilities,
        reasoning = reasoning,
        reasoningCapabilitiesJson = ProviderJson.encodeReasoningCapabilities(reasoningCapabilities),
        reasoningOverride = reasoningOverride,
        reasoningCapabilitiesOverrideJson = ProviderJson.encodeReasoningCapabilities(
            reasoningCapabilitiesOverride
        ),
        structuredOutput = structuredOutput,
        supportsTemperature = supportsTemperature,
        customHeadersJson = ProviderJson.encodeHeaders(customHeaders),
        customBodyJson = ProviderJson.encodeBody(customBody),
        // Extend only the remote source tag, retaining the legacy value for untouched rows.
        source = if (source == ModelSource.REMOTE && hasDisplayAlias) "remote:alias" else source.name.lowercase(),
        createdAt = createdAt,
        supportsImageEditing = supportsImageEditing,
        upstreamProviderName = upstreamProviderName,
        upstreamAccountCount = upstreamAccountCount,
        upstreamAccountPinsJson = ProviderJson.encodeStrings(upstreamAccountPins),
    )

private fun ProviderModelEntity.toDomain(): Model =
    Model(
        id = id,
        modelId = modelId,
        displayName = displayName,
        ownedBy = ownedBy,
        isEnabled = isEnabled,
        isBuiltIn = isBuiltIn,
        sortOrder = sortOrder,
        contextWindow = contextWindow,
        contextWindowOverride = contextWindowOverride,
        inputModalities = ProviderJson.decodeStrings(inputModalitiesJson).ifEmpty {
            listOf(Model.TEXT_MODALITY)
        },
        outputModalities = ProviderJson.decodeStrings(outputModalitiesJson).ifEmpty {
            listOf(Model.TEXT_MODALITY)
        },
        attachment = attachment,
        toolCall = toolCall,
        tryUnknownCapabilities = tryUnknownCapabilities,
        reasoning = reasoning,
        reasoningCapabilities = ProviderJson.decodeReasoningCapabilities(reasoningCapabilitiesJson),
        reasoningOverride = reasoningOverride,
        reasoningCapabilitiesOverride = ProviderJson.decodeReasoningCapabilities(
            reasoningCapabilitiesOverrideJson
        ),
        structuredOutput = structuredOutput,
        supportsTemperature = supportsTemperature,
        customHeaders = ProviderJson.decodeHeaders(customHeadersJson),
        customBody = ProviderJson.decodeBody(customBodyJson),
        hasDisplayAlias = source == "remote:alias",
        source = runCatching { ModelSource.valueOf(source.removeSuffix(":alias").uppercase()) }.getOrDefault(
            if (isBuiltIn) ModelSource.CATALOG else ModelSource.MANUAL
        ),
        createdAt = createdAt,
        supportsImageEditing = supportsImageEditing,
        upstreamProviderName = upstreamProviderName,
        upstreamAccountCount = upstreamAccountCount,
        upstreamAccountPins = ProviderJson.decodeStrings(upstreamAccountPinsJson),
    )

private object ProviderJson {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val headersSerializer = ListSerializer(CustomHeader.serializer())
    private val bodySerializer = ListSerializer(CustomBody.serializer())
    private val stringsSerializer = ListSerializer(String.serializer())

    fun encodeHeaders(headers: List<CustomHeader>): String =
        json.encodeToString(headersSerializer, headers)

    fun decodeHeaders(raw: String): List<CustomHeader> =
        runCatching { json.decodeFromString(headersSerializer, raw) }.getOrDefault(emptyList())

    fun encodeBody(body: List<CustomBody>): String =
        json.encodeToString(bodySerializer, body)

    fun decodeBody(raw: String): List<CustomBody> =
        runCatching { json.decodeFromString(bodySerializer, raw) }.getOrDefault(emptyList())

    fun encodeStrings(values: List<String>): String =
        json.encodeToString(stringsSerializer, values)

    fun decodeStrings(raw: String): List<String> =
        runCatching { json.decodeFromString(stringsSerializer, raw) }.getOrDefault(emptyList())

    fun encodeReasoningCapabilities(capabilities: ModelReasoningCapabilities?): String =
        capabilities?.let { json.encodeToString(ModelReasoningCapabilities.serializer(), it) } ?: "null"

    fun decodeReasoningCapabilities(raw: String): ModelReasoningCapabilities? =
        raw.takeUnless { it.isBlank() || it == "null" }
            ?.let { encoded ->
                runCatching {
                    json.decodeFromString(ModelReasoningCapabilities.serializer(), encoded)
                }.getOrNull()
            }
}
