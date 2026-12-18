package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderSourceResolverTest {
    @Test
    fun subscriptionAndUnknownAuthModesIgnoreApiKeyHints() {
        fun resolve(authMode: String) = ProviderSourceResolver.resolve(
            providerId = BuiltinProviderIds.KIMI_ID,
            sourceType = ProviderSourceTypes.DEEPSEEK,
            baseUrl = "https://api.anthropic.com",
            providerType = ProviderTypes.GEMINI,
            authMode = authMode,
        )

        assertEquals(ProviderSourceTypes.OPENAI, resolve(ProviderAuthModes.OPENAI_CHATGPT))
        assertEquals(ProviderSourceTypes.XAI, resolve(ProviderAuthModes.XAI_GROK))
        assertEquals(ProviderSourceTypes.CUSTOM, resolve("unknown"))
        assertEquals(ProviderSourceTypes.GEMINI, resolve(ProviderAuthModes.API_KEY))
    }

    @Test
    fun normalizedSourceOverridesBuiltinIdWhichOverridesHostAndProtocol() {
        fun resolve(id: String?, source: String?) = ProviderSourceResolver.resolve(
            providerId = id,
            sourceType = source,
            baseUrl = " https://api.deepseek.com/v1 ",
            providerType = ProviderTypes.ANTHROPIC,
        )

        assertEquals(ProviderSourceTypes.XAI, resolve(BuiltinProviderIds.KIMI_ID, " XAI "))
        assertEquals(ProviderSourceTypes.MOONSHOT, resolve(BuiltinProviderIds.KIMI_ID, "unknown"))
        assertEquals(ProviderSourceTypes.BAILIAN, resolve(BuiltinProviderIds.BAILIAN_ID, null))
        assertEquals(ProviderSourceTypes.DEEPSEEK, resolve(null, ProviderSourceTypes.CUSTOM))
    }

    @Test
    fun onlyRecognizedHostsOverrideTheProtocolFallback() {
        fun resolve(url: String?, type: String = ProviderTypes.OPENAI_COMPATIBLE) =
            ProviderSourceResolver.resolve(providerId = null, baseUrl = url, providerType = type)

        assertEquals(ProviderSourceTypes.BAILIAN, resolve("https://cn.maas.aliyuncs.com/v1"))
        assertEquals(ProviderSourceTypes.CUSTOM, resolve("https://notmaas.aliyuncs.com/v1"))
        assertEquals(ProviderSourceTypes.CUSTOM, resolve("https://api.openai.com.example.invalid/v1"))
        assertEquals(ProviderSourceTypes.ANTHROPIC, resolve("invalid", ProviderTypes.ANTHROPIC))
        assertEquals(ProviderSourceTypes.CUSTOM, resolve(null))
    }
}
