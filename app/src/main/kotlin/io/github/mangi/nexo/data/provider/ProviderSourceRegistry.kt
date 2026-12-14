package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.runtimeProviderType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object ProviderSourceRegistry {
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

    fun normalize(sourceType: String?): String {
        val normalized = sourceType?.trim()?.lowercase().orEmpty()
        return normalized.takeIf { it in knownSourceTypes } ?: ProviderSourceTypes.CUSTOM
    }

    fun resolve(provider: ProviderSetting): String = when (provider.authMode) {
        ProviderAuthModes.OPENAI_CHATGPT, ProviderAuthModes.XAI_GROK ->
            checkNotNull(ProviderConnectionProfile.forAuthMode(provider.authMode)).sourceType
        ProviderAuthModes.API_KEY -> resolve(
            providerId = provider.id,
            sourceType = provider.sourceType,
            baseUrl = provider.baseUrl,
            providerType = provider.runtimeProviderType,
        )
        // An unknown auth mode is displayable, but must not inherit an API-key/source profile.
        else -> ProviderSourceTypes.CUSTOM
    }

    fun resolve(
        providerId: String?,
        sourceType: String? = null,
        baseUrl: String?,
        providerType: String,
    ): String {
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
            BuiltinProviders.OPENAI_ID -> ProviderSourceTypes.OPENAI
            BuiltinProviders.XAI_ID -> ProviderSourceTypes.XAI
            BuiltinProviders.GEMINI_ID -> ProviderSourceTypes.GEMINI
            BuiltinProviders.ANTHROPIC_ID -> ProviderSourceTypes.ANTHROPIC
            BuiltinProviders.BAILIAN_ID -> ProviderSourceTypes.BAILIAN
            BuiltinProviders.DEEPSEEK_ID -> ProviderSourceTypes.DEEPSEEK
            BuiltinProviders.KIMI_ID -> ProviderSourceTypes.MOONSHOT
            BuiltinProviders.MIMO_ID -> ProviderSourceTypes.MIMO
            BuiltinProviders.MINIMAX_ID -> ProviderSourceTypes.MINIMAX
            BuiltinProviders.STEPFUN_ID -> ProviderSourceTypes.STEPFUN
            BuiltinProviders.SILICONFLOW_ID -> ProviderSourceTypes.SILICONFLOW
            BuiltinProviders.OPENROUTER_ID -> ProviderSourceTypes.OPENROUTER
            BuiltinProviders.TENCENT_TOKENHUB_ID -> ProviderSourceTypes.TENCENT_TOKENHUB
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
