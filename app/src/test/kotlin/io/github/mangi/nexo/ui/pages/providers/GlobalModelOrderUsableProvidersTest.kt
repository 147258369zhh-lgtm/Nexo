package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.model.resolveUsableFallbackProviders
import io.github.mangi.nexo.application.model.resolveCandidatePickerProviders
import io.github.mangi.nexo.application.model.ModelCatalogProjector
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalModelOrderUsableProvidersTest {
    @Test
    fun strippedDisplayProvidersWithReadyCredentialsRemainSelectableForFallbackPool() {
        val rawProvider = OpenAiCompatibleProviderSetting(
            id = "openai-cloud",
            name = "OpenAI Relay",
            baseUrl = "https://api.example.com/v1",
            apiKey = "sk-secret-token",
            isEnabled = true,
            models = listOf(
                Model(id = "m-gpt", modelId = "gpt-5", displayName = "GPT-5", isEnabled = true),
                Model(id = "m-claude", modelId = "claude-sonnet-4-5", displayName = "Claude 4.5", isEnabled = true),
                Model(id = "m-image", modelId = "gpt-image-1", displayName = "GPT Image", isEnabled = true),
                Model(id = "m-off", modelId = "gpt-4o-mini", displayName = "Disabled", isEnabled = false),
            ),
        )
        // Mirrors ModelCatalogSnapshot.displayProviders where apiKey is stripped to "".
        val displayProvider = ModelCatalogProjector.stripSecrets(rawProvider)
        assertEquals("", displayProvider.apiKey)

        val usable = resolveUsableFallbackProviders(
            providers = listOf(displayProvider),
            credentialReady = mapOf(displayProvider.id to true),
        )
        assertEquals(1, usable.size)
        assertEquals(listOf("m-gpt", "m-claude", "m-image"), usable.single().models.map(Model::id))

        val picker = resolveCandidatePickerProviders(
            usableProviders = usable,
            existingCandidates = listOf(ModelCandidateBinding(providerId = "openai-cloud", modelId = "m-gpt")),
        )
        assertEquals(1, picker.size)
        // Excludes already-selected m-gpt and dedicated image model m-image.
        assertEquals(listOf("m-claude"), picker.single().models.map(Model::id))
    }

    @Test
    fun providersWithoutReadyCredentialsAreExcluded() {
        val unconfigured = OpenAiCompatibleProviderSetting(
            id = "no-key",
            name = "Unconfigured",
            baseUrl = "https://api.example.com/v1",
            apiKey = "",
            isEnabled = true,
            models = listOf(Model(id = "m-1", modelId = "gpt-5", displayName = "GPT-5", isEnabled = true)),
        )
        val usable = resolveUsableFallbackProviders(
            providers = listOf(unconfigured),
            credentialReady = mapOf(unconfigured.id to false),
        )
        assertTrue(usable.isEmpty())
    }
}
