package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ModelConfigurationValidatorTest {
    private data class Config(
        override val baseUrl: String = "https://api.example.test/v1",
        override val apiKey: String = "secret",
        override val providerId: String = "provider",
        override val model: String = "chat-model",
        override val extraBodyJson: String = "",
        override val apiKeyAuthentication: Boolean = true,
        override val accountAuthentication: Boolean = false,
        override val gatewayAuthentication: Boolean = false,
        override val localOrPrivateEndpoint: Boolean = false,
        override val dedicatedImageGenerationModel: Boolean = false,
        override val reasoningMandatory: Boolean = false,
        override val reasoningDisabled: Boolean = false,
    ) : ModelConfigurationInput

    @Test fun apiKeyAndPrivateOrGatewayEndpointRulesRemainDistinct() {
        ModelConfigurationValidator.validate(Config(apiKey = "" , localOrPrivateEndpoint = true))
        ModelConfigurationValidator.validate(Config(apiKey = "", gatewayAuthentication = true))
        assertThrows(IllegalArgumentException::class.java) {
            ModelConfigurationValidator.validate(Config(apiKey = "", localOrPrivateEndpoint = false))
        }
    }

    @Test fun kiloKeylessRequiresExactIdentityAndEndpoint() {
        val kilo = Config(providerId = "public-kilo", baseUrl = "https://api.kilo.ai/api/gateway", apiKey = "")
        ModelConfigurationValidator.validate(kilo)
        assertThrows(IllegalArgumentException::class.java) { ModelConfigurationValidator.validate(kilo.copy(providerId = "other")) }
        assertThrows(IllegalArgumentException::class.java) { ModelConfigurationValidator.validate(kilo.copy(baseUrl = "https://evil.invalid")) }
    }

    @Test fun accountAuthRequiresProviderIdentityAndForbidsApiKeys() {
        ModelConfigurationValidator.validate(Config(apiKey = "", apiKeyAuthentication = false, accountAuthentication = true))
        val missing = assertThrows(IllegalArgumentException::class.java) {
            ModelConfigurationValidator.validate(Config(apiKey = "", providerId = "", apiKeyAuthentication = false, accountAuthentication = true))
        }
        assertEquals("账号登录缺少服务商标识，请重新选择服务商", missing.message)
        assertThrows(IllegalArgumentException::class.java) {
            ModelConfigurationValidator.validate(Config(apiKeyAuthentication = false, accountAuthentication = true))
        }
    }

    @Test fun imageOnlyModelsAndMandatoryReasoningKeepTheirStableFailures() {
        val image = assertThrows(AgentModelFailure::class.java) {
            ModelConfigurationValidator.validate(Config(dedicatedImageGenerationModel = true))
        }
        assertEquals("IMAGE_MODEL_IS_NOT_CHAT", image.code)
        assertThrows(IllegalArgumentException::class.java) {
            ModelConfigurationValidator.validate(Config(reasoningMandatory = true, reasoningDisabled = true))
        }
        assertThrows(IllegalStateException::class.java) {
            ModelConfigurationValidator.validate(Config(extraBodyJson = "{broken"))
        }
    }
}
