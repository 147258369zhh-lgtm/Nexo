package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltinProvidersTest {
    @Test
    fun builtInsKeepStablePresetMetadataWithoutInliningModels() {
        val providers = BuiltinProviders.PROVIDERS.associateBy { it.id }

        assertTrue(providers[BuiltinProviders.OPENAI_ID] is OpenAiCompatibleProviderSetting)
        assertTrue(providers[BuiltinProviders.ANTHROPIC_ID] is AnthropicProviderSetting)
        assertEquals(0, providers.getValue(BuiltinProviders.OPENAI_ID).models.size)
        assertEquals(
            OpenAiEndpointMode.RESPONSES,
            (providers.getValue(BuiltinProviders.OPENAI_ID) as OpenAiCompatibleProviderSetting).endpointMode,
        )
        assertEquals(false, providers.getValue(BuiltinProviders.OPENAI_ID).hostedWebSearchEnabled)
        assertEquals(0, providers.getValue(BuiltinProviders.BAILIAN_ID).models.size)
        assertEquals(0, providers.getValue(BuiltinProviders.MIMO_ID).models.size)
        val tokenHub = providers.getValue(BuiltinProviders.TENCENT_TOKENHUB_ID)
        assertTrue(tokenHub is OpenAiCompatibleProviderSetting)
        assertEquals("https://tokenhub.tencentmaas.com/v1", tokenHub.baseUrl)
        assertEquals(ProviderSourceTypes.TENCENT_TOKENHUB, tokenHub.sourceType)
        assertEquals(0, tokenHub.models.size)
        assertEquals(0, providers.getValue(BuiltinProviders.MINIMAX_ID).models.size)
        assertEquals(0, providers.getValue(BuiltinProviders.STEPFUN_ID).models.size)
        assertEquals("https://api.moonshot.cn/v1", providers.getValue(BuiltinProviders.KIMI_ID).baseUrl)
        assertEquals(ProviderSourceTypes.BAILIAN, providers.getValue(BuiltinProviders.BAILIAN_ID).sourceType)
        assertEquals(ProviderSourceTypes.MOONSHOT, providers.getValue(BuiltinProviders.KIMI_ID).sourceType)
        assertEquals(ProviderSourceTypes.MIMO, providers.getValue(BuiltinProviders.MIMO_ID).sourceType)
        assertEquals(ProviderSourceTypes.MINIMAX, providers.getValue(BuiltinProviders.MINIMAX_ID).sourceType)
        assertEquals(ProviderSourceTypes.STEPFUN, providers.getValue(BuiltinProviders.STEPFUN_ID).sourceType)
        assertEquals("https://api.x.ai/v1", providers.getValue(BuiltinProviders.XAI_ID).baseUrl)
        assertEquals(ProviderSourceTypes.XAI, providers.getValue(BuiltinProviders.XAI_ID).sourceType)
    }

    @Test
    fun tokenHubResolvesTheBuiltinAndExactRegionalHosts() {
        assertEquals(
            ProviderSourceTypes.TENCENT_TOKENHUB,
            ProviderSourceResolver.resolve(
                providerId = BuiltinProviders.TENCENT_TOKENHUB_ID,
                baseUrl = "https://tokenhub.tencentmaas.com/v1",
                providerType = "openai_compatible",
            ),
        )
        for (host in listOf("tokenhub.tencentmaas.com", "tokenhub-intl.tencentmaas.com")) {
            assertEquals(ProviderSourceTypes.TENCENT_TOKENHUB, ProviderSourceResolver.resolve(
                providerId = "custom", baseUrl = "https://$host/v1", providerType = "openai_compatible",
            ))
        }
        assertEquals(ProviderSourceTypes.CUSTOM, ProviderSourceResolver.resolve(
            providerId = "custom", baseUrl = "https://tokenhub.tencentmaas.com.example.invalid/v1", providerType = "openai_compatible",
        ))
    }

    @Test
    fun xaiBrandingUsesExactOfficialHosts() {
        for (host in listOf("api.x.ai", "cli-chat-proxy.grok.com")) {
            assertEquals(ProviderSourceTypes.XAI, ProviderSourceResolver.resolve(
                providerId = "custom", baseUrl = "https://$host/v1", providerType = "openai_compatible",
            ))
        }
        assertEquals(ProviderSourceTypes.CUSTOM, ProviderSourceResolver.resolve(
            providerId = "custom", baseUrl = "https://api.x.ai.example.invalid/v1", providerType = "openai_compatible",
        ))
    }
}
