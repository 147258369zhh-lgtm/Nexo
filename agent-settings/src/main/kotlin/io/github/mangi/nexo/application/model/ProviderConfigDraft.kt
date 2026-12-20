package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.agent.model.CustomHeaderFilter
import io.github.mangi.nexo.agent.model.VertexEndpoint
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import java.util.UUID

data class ProviderHeaderDraft(
    val id: String = UUID.randomUUID().toString(),
    val header: CustomHeader = CustomHeader("", ""),
)

data class ProviderConfigDraft(
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val systemPrompt: String,
    val isEnabled: Boolean,
    val endpointMode: String,
    val hostedWebSearchEnabled: Boolean,
    val anthropicVersion: String,
    val headers: List<ProviderHeaderDraft> = emptyList(),
    val authMode: String = ProviderAuthModes.API_KEY,
    val vertexProject: String = "",
    val vertexLocation: String = VertexEndpoint.DEFAULT_LOCATION,
    val allowInsecureHttp: Boolean = false,
) {
    companion object {
        fun from(provider: ProviderSetting): ProviderConfigDraft = ProviderConfigDraft(
            headers = provider.customHeaders.map { ProviderHeaderDraft(header = it) },
            name = provider.name,
            baseUrl = if (provider is GeminiProviderSetting && GeminiEndpointMode.isVertex(provider.geminiEndpointMode)) {
                GeminiProviderSetting.DEFAULT_BASE_URL
            } else provider.baseUrl,
            apiKey = provider.apiKey,
            authMode = provider.authMode,
            allowInsecureHttp = provider.allowInsecureHttp,
            systemPrompt = provider.systemPrompt.orEmpty(),
            isEnabled = provider.isEnabled,
            endpointMode = when (provider) {
                is OpenAiCompatibleProviderSetting -> provider.endpointMode
                is CustomProviderSetting -> provider.endpointMode
                is GeminiProviderSetting -> provider.geminiEndpointMode
                is AnthropicProviderSetting -> ""
            },
            vertexProject = VertexEndpoint.projectAndLocation(provider.baseUrl)?.first.orEmpty(),
            vertexLocation = VertexEndpoint.projectAndLocation(provider.baseUrl)?.second ?: VertexEndpoint.DEFAULT_LOCATION,
            hostedWebSearchEnabled = provider.hostedWebSearchEnabled,
            anthropicVersion = (provider as? AnthropicProviderSetting)?.anthropicVersion
                ?: AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION,
        )
    }
}

private fun buildUpdatedProvider(
    source: ProviderSetting,
    name: String,
    baseUrl: String,
    apiKey: String,
    systemPrompt: String,
    isEnabled: Boolean,
    endpointMode: String,
    hostedWebSearchEnabled: Boolean,
    anthropicVersion: String,
    customHeaders: List<CustomHeader>,
    authMode: String = source.authMode,
    allowInsecureHttp: Boolean = source.allowInsecureHttp,
): ProviderSetting {
    val prompt = systemPrompt.trim().takeIf { it.isNotBlank() }
    val profile = ProviderConnectionProfile.forAuthMode(authMode)
    return when (source) {
        is OpenAiCompatibleProviderSetting -> source.copy(
            customHeaders = customHeaders.map { it.copy(name = it.name.trim()) },
            name = name.trim(),
            baseUrl = profile?.baseUrl ?: baseUrl.trim(),
            apiKey = apiKey.trim(),
            authMode = authMode,
            systemPrompt = prompt,
            isEnabled = isEnabled,
            endpointMode = profile?.endpointMode ?: endpointMode,
            hostedWebSearchEnabled = hostedWebSearchEnabled,
            allowInsecureHttp = allowInsecureHttp,
        )
        is CustomProviderSetting -> source.copy(
            customHeaders = customHeaders.map { it.copy(name = it.name.trim()) },
            name = name.trim(),
            baseUrl = profile?.baseUrl ?: baseUrl.trim(),
            apiKey = apiKey.trim(),
            authMode = authMode,
            systemPrompt = prompt,
            isEnabled = isEnabled,
            endpointMode = profile?.endpointMode ?: endpointMode,
            hostedWebSearchEnabled = hostedWebSearchEnabled,
            allowInsecureHttp = allowInsecureHttp,
        )
        is GeminiProviderSetting -> source.copy(
            geminiEndpointMode = endpointMode,
            customHeaders = if (GeminiEndpointMode.isVertex(endpointMode)) emptyList() else customHeaders.map { it.copy(name = it.name.trim()) },
            customBody = if (GeminiEndpointMode.isVertex(endpointMode)) emptyList() else source.customBody,
            name = name.trim(),
            baseUrl = baseUrl.trim(),
            apiKey = apiKey.trim(),
            systemPrompt = prompt,
            isEnabled = isEnabled,
            hostedWebSearchEnabled = hostedWebSearchEnabled,
            allowInsecureHttp = allowInsecureHttp,
        )
        is AnthropicProviderSetting -> source.copy(
            customHeaders = customHeaders.map { it.copy(name = it.name.trim()) },
            name = name.trim(),
            baseUrl = baseUrl.trim(),
            apiKey = apiKey.trim(),
            systemPrompt = prompt,
            isEnabled = isEnabled,
            anthropicVersion = anthropicVersion.trim().ifBlank { AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION },
            allowInsecureHttp = allowInsecureHttp,
        )
    }
}

fun ProviderConfigDraft.toProvider(source: ProviderSetting): ProviderSetting = buildUpdatedProvider(
    source = source,
    name = name,
    baseUrl = resolvedBaseUrl(),
    apiKey = apiKey,
    systemPrompt = systemPrompt,
    isEnabled = isEnabled,
    endpointMode = endpointMode,
    hostedWebSearchEnabled = hostedWebSearchEnabled,
    anthropicVersion = anthropicVersion,
    customHeaders = headers.map { it.header },
    authMode = authMode,
    allowInsecureHttp = allowInsecureHttp,
)

fun providerAccountAuthMode(provider: ProviderSetting): String? {
    if (provider is AnthropicProviderSetting || provider is GeminiProviderSetting) return null
    if (ProviderAuthModes.isOAuth(provider.authMode)) return provider.authMode
    return when (ProviderSourceRegistry.resolve(provider)) {
        ProviderSourceTypes.OPENAI -> ProviderAuthModes.OPENAI_CHATGPT
        ProviderSourceTypes.XAI -> ProviderAuthModes.XAI_GROK
        else -> null
    }
}

fun ProviderConfigDraft.withAuthMode(mode: String, provider: ProviderSetting): ProviderConfigDraft {
    val profile = ProviderConnectionProfile.forAuthMode(mode)
    if (profile != null) return copy(
        authMode = mode,
        baseUrl = profile.baseUrl,
        endpointMode = profile.endpointMode,
        hostedWebSearchEnabled = hostedWebSearchEnabled && profile.endpointMode == OpenAiEndpointMode.RESPONSES,
    )
    val original = ProviderConfigDraft.from(provider)
    if (provider.authMode == ProviderAuthModes.API_KEY) return copy(
        authMode = mode,
        baseUrl = original.baseUrl,
        endpointMode = original.endpointMode,
    )
    val apiProvider = checkNotNull(BuiltinProviders.providerById(
        if (authMode == ProviderAuthModes.XAI_GROK) BuiltinProviders.XAI_ID else BuiltinProviders.OPENAI_ID,
    ))
    return copy(
        authMode = mode,
        baseUrl = apiProvider.baseUrl,
        endpointMode = ProviderConfigDraft.from(apiProvider).endpointMode,
    )
}

fun ProviderConfigDraft.withGeminiMode(mode: String): ProviderConfigDraft {
    if (mode == endpointMode) return this
    return copy(
        endpointMode = mode,
        apiKey = "",
        headers = if (GeminiEndpointMode.isVertex(mode)) emptyList() else headers,
        hostedWebSearchEnabled = if (GeminiEndpointMode.isVertex(mode)) false else hostedWebSearchEnabled,
    )
}

private fun ProviderConfigDraft.resolvedBaseUrl(): String = when (endpointMode) {
    GeminiEndpointMode.VERTEX_STANDARD -> VertexEndpoint.standardBase(vertexProject, vertexLocation)
    GeminiEndpointMode.VERTEX_EXPRESS -> VertexEndpoint.EXPRESS_BASE
    else -> baseUrl
}

enum class ProviderDraftIssue { EMPTY_NAME, INVALID_URL, MAGPIE_HTTPS, MAGPIE_KEY, MAGPIE_FIELDS }

fun ProviderConfigDraft.validationError(message: (ProviderDraftIssue) -> String): String? {
    if (name.isBlank()) return message(ProviderDraftIssue.EMPTY_NAME)
    val base = runCatching { resolvedBaseUrl() }.getOrElse { return it.message ?: "Vertex AI 地址无效" }
    if (GeminiEndpointMode.isVertex(endpointMode) && isEnabled && apiKey.isBlank()) {
        return "请填写此接入方式对应的 Google Cloud API Key"
    }
    val uri = runCatching { java.net.URI(base.trim()) }.getOrNull()
    if (uri == null || uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank()) {
        return message(ProviderDraftIssue.INVALID_URL)
    }
    if (endpointMode == EmbeddedMagpieConnection.MODE) {
        if (!EmbeddedMagpieConnection.validEndpoint(base)) return message(ProviderDraftIssue.MAGPIE_HTTPS)
        if (isEnabled && !EmbeddedMagpieConnection.validKey(apiKey.trim())) {
            return message(ProviderDraftIssue.MAGPIE_KEY)
        }
        if (headers.isNotEmpty()) return message(ProviderDraftIssue.MAGPIE_FIELDS)
    } else if (endpointMode != EmbeddedMagpieConnection.GATEWAY_MODE &&
        !GeminiEndpointMode.isVertex(endpointMode) &&
        requiresExplicitHttpOptIn(base) &&
        !allowInsecureHttp
    ) {
        return "当前接口地址使用非本机 HTTP，请改用 HTTPS 或开启「允许此服务商使用 HTTP」"
    }
    return CustomHeaderFilter.validationError(headers.map { it.header })
}

fun requiresExplicitHttpOptIn(value: String): Boolean {
    val trimmed = value.trim()
    val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return false
    if (!uri.scheme.equals("http", ignoreCase = true)) return false
    val host = uri.host?.removeSurrounding("[", "]")?.lowercase()?.takeIf { it.isNotBlank() } ?: return false
    return host !in setOf("127.0.0.1", "localhost", "::1")
}

/** Local OpenAI-compatible services commonly expose model semantics that differ from cloud APIs. */
fun isLocalModelServiceUrl(value: String): Boolean {
    val host = runCatching { java.net.URI(value.trim()).host }
        .getOrNull()
        ?.removeSurrounding("[", "]")
        ?.lowercase()
    if (host == "magpie.local" || host?.endsWith(".magpie.local") == true) {
        return false
    }
    return ProviderEndpoint.isLocalOrPrivate(value)
}
