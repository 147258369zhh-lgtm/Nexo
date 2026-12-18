package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val knownSourceTypes = setOf(
    ProviderSourceTypes.CUSTOM,
    ProviderSourceTypes.OPENAI,
    ProviderSourceTypes.XAI,
    ProviderSourceTypes.ANTHROPIC,
    ProviderSourceTypes.GEMINI,
    ProviderSourceTypes.BAILIAN,
    ProviderSourceTypes.DEEPSEEK,
    ProviderSourceTypes.MOONSHOT,
    ProviderSourceTypes.MIMO,
    ProviderSourceTypes.MINIMAX,
    ProviderSourceTypes.STEPFUN,
    ProviderSourceTypes.SILICONFLOW,
    ProviderSourceTypes.OPENROUTER,
    ProviderSourceTypes.TENCENT_TOKENHUB,
)

/** The app adds a ProviderSetting overload while request builders use the same field-based rules. */
object ProviderSourceResolver {
    fun normalize(sourceType: String?): String {
        val normalized = sourceType?.trim()?.lowercase().orEmpty()
        return normalized.takeIf { it in knownSourceTypes } ?: ProviderSourceTypes.CUSTOM
    }

    fun resolve(
        providerId: String?,
        sourceType: String? = null,
        baseUrl: String?,
        providerType: String,
        authMode: String = ProviderAuthModes.API_KEY,
    ): String {
        if (ProviderAuthModes.isOAuth(authMode)) {
            return checkNotNull(ProviderConnectionProfile.forAuthMode(authMode)).sourceType
        }
        // An unknown auth mode is displayable, but must not inherit an API-key/source profile.
        if (authMode != ProviderAuthModes.API_KEY) return ProviderSourceTypes.CUSTOM
        if (providerType == ProviderTypes.GEMINI) return ProviderSourceTypes.GEMINI
        val normalized = normalize(sourceType)
        if (normalized != ProviderSourceTypes.CUSTOM) {
            return normalized
        }
        sourceTypeFromProviderId(providerId)?.let { return it }
        sourceTypeFromBaseUrl(baseUrl)?.let { return it }
        if (providerType == ProviderTypes.ANTHROPIC) {
            return ProviderSourceTypes.ANTHROPIC
        }
        return ProviderSourceTypes.CUSTOM
    }

    private fun sourceTypeFromProviderId(providerId: String?): String? =
        when (providerId) {
            BuiltinProviderIds.OPENAI_ID -> ProviderSourceTypes.OPENAI
            BuiltinProviderIds.XAI_ID -> ProviderSourceTypes.XAI
            BuiltinProviderIds.GEMINI_ID -> ProviderSourceTypes.GEMINI
            BuiltinProviderIds.ANTHROPIC_ID -> ProviderSourceTypes.ANTHROPIC
            BuiltinProviderIds.BAILIAN_ID -> ProviderSourceTypes.BAILIAN
            BuiltinProviderIds.DEEPSEEK_ID -> ProviderSourceTypes.DEEPSEEK
            BuiltinProviderIds.KIMI_ID -> ProviderSourceTypes.MOONSHOT
            BuiltinProviderIds.MIMO_ID -> ProviderSourceTypes.MIMO
            BuiltinProviderIds.MINIMAX_ID -> ProviderSourceTypes.MINIMAX
            BuiltinProviderIds.STEPFUN_ID -> ProviderSourceTypes.STEPFUN
            BuiltinProviderIds.SILICONFLOW_ID -> ProviderSourceTypes.SILICONFLOW
            BuiltinProviderIds.OPENROUTER_ID -> ProviderSourceTypes.OPENROUTER
            BuiltinProviderIds.TENCENT_TOKENHUB_ID -> ProviderSourceTypes.TENCENT_TOKENHUB
            else -> null
        }

    private fun sourceTypeFromBaseUrl(baseUrl: String?): String? {
        val httpUrl = baseUrl?.trim()?.toHttpUrlOrNull() ?: return null
        return when {
            httpUrl.host == "api.openai.com" -> ProviderSourceTypes.OPENAI
            httpUrl.host == "api.x.ai" || httpUrl.host == "cli-chat-proxy.grok.com" -> ProviderSourceTypes.XAI
            httpUrl.host == "api.anthropic.com" -> ProviderSourceTypes.ANTHROPIC
            httpUrl.host == "api.deepseek.com" -> ProviderSourceTypes.DEEPSEEK
            httpUrl.host == "api.moonshot.cn" -> ProviderSourceTypes.MOONSHOT
            httpUrl.host == "api.moonshot.ai" -> ProviderSourceTypes.MOONSHOT
            httpUrl.host == "api.xiaomimimo.com" -> ProviderSourceTypes.MIMO
            httpUrl.host == "api.minimax.io" -> ProviderSourceTypes.MINIMAX
            httpUrl.host == "api.minimaxi.com" -> ProviderSourceTypes.MINIMAX
            httpUrl.host == "api.stepfun.com" -> ProviderSourceTypes.STEPFUN
            httpUrl.host == "dashscope.aliyuncs.com" -> ProviderSourceTypes.BAILIAN
            httpUrl.host.endsWith(".maas.aliyuncs.com") -> ProviderSourceTypes.BAILIAN
            httpUrl.host == "api.siliconflow.cn" -> ProviderSourceTypes.SILICONFLOW
            httpUrl.host == "openrouter.ai" -> ProviderSourceTypes.OPENROUTER
            httpUrl.host == "tokenhub.tencentmaas.com" ||
                httpUrl.host == "tokenhub-intl.tencentmaas.com" -> ProviderSourceTypes.TENCENT_TOKENHUB
            else -> null
        }
    }
}
