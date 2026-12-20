package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile

class ModelProviderRouter<P : ModelProvider<*>>(
    private val liteRt: () -> P,
    private val gguf: () -> P,
    private val mnn: () -> P,
    private val chat: () -> P,
    private val responses: () -> P,
    private val anthropic: () -> P,
    private val gemini: () -> P,
    private val vertex: () -> P,
) {
    fun isEmbeddedClient(config: ModelConfig, provider: P): Boolean =
        config.isEmbeddedLocalTextModel() && provider === getClient(config)

    fun getClient(config: ModelConfig): P {
        if (config.providerId.startsWith("package-ai-")) {
            error("旧插件模型服务商已移除，请切换至其他可用模型服务商")
        }
        if (config.providerId == LocalEngineKind.BUILTIN_LITERT_PROVIDER_ID) {
            return liteRt()
        }
        if (config.providerId == LocalEngineKind.BUILTIN_GGUF_PROVIDER_ID) {
            return gguf()
        }
        if (config.providerId == LocalEngineKind.BUILTIN_MNN_PROVIDER_ID) {
            return mnn()
        }
        if (config.openAiEndpointMode == EmbeddedMagpieConnection.MODE ||
            config.openAiEndpointMode == EmbeddedMagpieConnection.GATEWAY_MODE
        ) return chat()
        ProviderConnectionProfile.forAuthMode(config.authMode)?.let { profile ->
            return when (profile.endpointMode) {
                OpenAiEndpointMode.RESPONSES -> responses()
                else -> chat()
            }
        }
        return when (config.providerType) {
            ProviderTypes.OPENAI_COMPATIBLE -> when (config.openAiEndpointMode) {
                OpenAiEndpointMode.RESPONSES -> responses()
                else -> chat()
            }
            ProviderTypes.ANTHROPIC -> anthropic()
            ProviderTypes.GEMINI -> when (config.geminiEndpointMode) {
                io.github.mangi.nexo.data.model.GeminiEndpointMode.AI_STUDIO -> gemini()
                io.github.mangi.nexo.data.model.GeminiEndpointMode.VERTEX_STANDARD,
                io.github.mangi.nexo.data.model.GeminiEndpointMode.VERTEX_EXPRESS -> vertex()
                else -> error("未知 Gemini 接入模式")
            }
            else -> error("不支持的 Provider 协议类型：${config.providerType}")
        }
    }
}
