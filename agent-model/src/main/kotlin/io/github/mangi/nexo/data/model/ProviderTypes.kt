package io.github.mangi.nexo.data.model

object ProviderTypes {
    const val DEFAULT_ANTHROPIC_VERSION = "2023-06-01"
    const val OPENAI_COMPATIBLE = "openai_compatible"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val CUSTOM = "custom"
}

object OpenAiEndpointMode {
    const val MAGPIE_GATEWAY = "embedded_magpie_gateway"
    const val CHAT_COMPLETIONS = "chat_completions"
    const val RESPONSES = "responses"
}

object ProviderAuthModes {
    const val API_KEY = "api_key"
    const val OPENAI_CHATGPT = "openai_chatgpt"
    const val XAI_GROK = "xai_grok"

    fun isOAuth(mode: String): Boolean = mode == OPENAI_CHATGPT || mode == XAI_GROK
}

object ProviderSourceTypes {
    const val CUSTOM = "custom"
    const val OPENAI = "openai"
    const val XAI = "xai"
    const val ANTHROPIC = "anthropic"
    const val GEMINI = "gemini"
    const val BAILIAN = "bailian"
    const val DEEPSEEK = "deepseek"
    const val MOONSHOT = "moonshot"
    const val MIMO = "mimo"
    const val MINIMAX = "minimax"
    const val STEPFUN = "stepfun"
    const val SILICONFLOW = "siliconflow"
    const val OPENROUTER = "openrouter"
    const val TENCENT_TOKENHUB = "tencent_tokenhub"
}

fun String.isDedicatedOpenAiImageModel(): Boolean {
    val id = trim()
    return id.startsWith("gpt-image-", ignoreCase = true) || id.equals("dall-e-2", true) || id.equals("dall-e-3", true)
}
