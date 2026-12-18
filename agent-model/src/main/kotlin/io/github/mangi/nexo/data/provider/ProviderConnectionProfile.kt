package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes

/** 订阅凭据与官方服务地址绑定，用户配置不能改变其发送目标或计费通道。 */
enum class ProviderConnectionProfile(
    val authMode: String,
    val baseUrl: String,
    val endpointMode: String,
    val sourceType: String,
    val displayName: String,
) {
    OPENAI_CODEX(
        ProviderAuthModes.OPENAI_CHATGPT,
        "https://chatgpt.com/backend-api/codex",
        OpenAiEndpointMode.RESPONSES,
        ProviderSourceTypes.OPENAI,
        "Codex · ChatGPT",
    ),
    XAI_GROK(
        ProviderAuthModes.XAI_GROK,
        "https://cli-chat-proxy.grok.com/v1",
        OpenAiEndpointMode.CHAT_COMPLETIONS,
        ProviderSourceTypes.XAI,
        "Grok",
    );

    val providerType: String get() = ProviderTypes.OPENAI_COMPATIBLE
    val inferenceUrl: String get() = when (endpointMode) {
        OpenAiEndpointMode.RESPONSES -> "$baseUrl/responses"
        else -> "$baseUrl/chat/completions"
    }

    companion object {
        val connectable: List<ProviderConnectionProfile> = listOf(OPENAI_CODEX, XAI_GROK)

        fun forAuthMode(authMode: String): ProviderConnectionProfile? = when (authMode) {
            ProviderAuthModes.API_KEY -> null
            ProviderAuthModes.OPENAI_CHATGPT -> OPENAI_CODEX
            ProviderAuthModes.XAI_GROK -> XAI_GROK
            else -> error("不支持的服务商认证方式")
        }
    }
}
