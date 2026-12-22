package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.provider.PublicModelChannels
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.CustomBody
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class PublicModelChannelsTest {
    @Test fun publicSettingsRequireFixedConfiguration() {
        val preset = PublicModelChannels.preset(PublicModelChannels.OPENCODE)
        PublicModelChannels.validateSetting(preset)
        listOf(
            preset.copy(name = "other"),
            preset.copy(baseUrl = "https://evil.invalid"),
            preset.copy(apiKey = "other"),
            preset.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT),
            preset.copy(allowInsecureHttp = true),
            preset.copy(customHeaders = listOf(CustomHeader("X-Test", "value"))),
            preset.copy(customBody = listOf(CustomBody("test", JsonPrimitive(true)))),
            AnthropicProviderSetting(id = preset.id, name = preset.name, baseUrl = preset.baseUrl),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { PublicModelChannels.validateSetting(invalid) }
        }
    }

    @Test fun publicRequestRejectsModelOverrides() {
        for (id in listOf(PublicModelChannels.KILO, PublicModelChannels.OPENCODE)) {
            val preset = PublicModelChannels.preset(id)
            val config = ModelConfig(providerId = id, baseUrl = preset.baseUrl, apiKey = preset.apiKey, model = "m", systemPrompt = "")
            config.validate()
            listOf(
                config.copy(extraBodyJson = """{"model":"other"}"""),
                config.copy(customBody = listOf(CustomBody("test", JsonPrimitive(true)))),
                config.copy(customHeaders = listOf(CustomHeader("Cookie", "x"))),
                config.copy(baseUrl = "https://other.invalid"),
            ).forEach { invalid ->
                assertThrows(IllegalArgumentException::class.java) { invalid.validate() }
            }
        }
    }

    @Test fun shorterRateLimitCannotReduceExistingDeadline() {
        val field = PublicModelChannels::class.java.getDeclaredField("cooldowns")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val cooldowns = field.get(PublicModelChannels) as MutableMap<String, Long>
        try {
            PublicModelChannels.rateLimited(PublicModelChannels.OPENCODE, "60")
            val deadline = cooldowns.getValue(PublicModelChannels.OPENCODE)
            PublicModelChannels.rateLimited(PublicModelChannels.OPENCODE, "1")
            assertEquals(deadline, cooldowns.getValue(PublicModelChannels.OPENCODE))
            PublicModelChannels.rateLimited(PublicModelChannels.OPENCODE, "999999999999999999")
            assertEquals(Long.MAX_VALUE, cooldowns.getValue(PublicModelChannels.OPENCODE))
        } finally {
            cooldowns.remove(PublicModelChannels.OPENCODE)
        }
    }
    @Test fun kiloCatalogRequiresExplicitBooleanFreeFlag() {
        val models = KiloFreeCatalog.parse("""{"data":[{"id":"free","isFree":true},{"id":"paid","isFree":false},{"id":"missing"},{"id":"string","isFree":"true"}]}""")
        assertEquals(listOf("free"), models.map { it.modelId })
        PublicModelChannels.updateFreeModels(models.map { it.modelId }.toSet())
        val endpoint = "https://api.kilo.ai/api/gateway/chat/completions".toHttpUrl()
        PublicModelChannels.validate(PublicModelChannels.KILO, endpoint, null, "free")
        assertThrows(IllegalArgumentException::class.java) { PublicModelChannels.validate(PublicModelChannels.KILO, endpoint, null, "paid") }
    }

    @Test fun fixedEndpointAndAuthenticationAreEnforced() {
        val endpoint = "https://opencode.ai/inference/v1/models".toHttpUrl()
        PublicModelChannels.validate(PublicModelChannels.OPENCODE, endpoint, "Bearer public", null)
        assertThrows(IllegalArgumentException::class.java) { PublicModelChannels.validate(PublicModelChannels.OPENCODE, endpoint, null, null) }
        assertThrows(IllegalArgumentException::class.java) { PublicModelChannels.validate(PublicModelChannels.OPENCODE, "https://evil.invalid/models".toHttpUrl(), "Bearer public", null) }
        assertThrows(IllegalArgumentException::class.java) { PublicModelChannels.validate(PublicModelChannels.KILO, "https://api.kilo.ai/api/gateway/models".toHttpUrl(), "Bearer public", null) }
    }
}
