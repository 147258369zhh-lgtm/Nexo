package io.github.mangi.nexo.application.capability

import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.WebToolsSettings
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.RelayMultimodalCapability
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RelayCapabilityDetectionTest {

    @Test
    fun detectsAllTenCapabilitiesFromTypicalOneApiNewApiOpenRouterModels() {
        val models = listOf(
            Model(id = "m1", modelId = "gpt-4.1", displayName = "GPT-4.1"),
            Model(id = "m2", modelId = "claude-sonnet-4-5", displayName = "Claude Sonnet 4.5"),
            Model(id = "m3", modelId = "black-forest-labs/flux-1.1-pro", displayName = "FLUX 1.1 Pro"),
            Model(id = "m4", modelId = "gpt-image-1", displayName = "GPT Image 1"),
            Model(id = "m5", modelId = "kling-v2-master", displayName = "Kling Video"),
            Model(id = "m6", modelId = "suno-v4", displayName = "Suno v4 Music"),
            Model(id = "m7", modelId = "cosyvoice-v2", displayName = "CosyVoice v2"),
            Model(id = "m8", modelId = "openai/whisper-large-v3", displayName = "Whisper Large v3"),
            Model(id = "m9", modelId = "mistral-ocr-latest", displayName = "Mistral OCR"),
            Model(id = "m10", modelId = "text-embedding-3-large", displayName = "Text Embedding 3 Large"),
            Model(id = "m11", modelId = "BAAI/bge-reranker-v2-m3", displayName = "BGE Reranker"),
            Model(id = "m12", modelId = "perplexity/sonar-pro", displayName = "Perplexity Sonar Pro"),
        )

        val (caps, chosen) = RelayCapabilityOverrideStore.detectCapabilitiesFromModels(models)

        assertEquals(RelayMultimodalCapability.entries.toSet(), caps)
        assertEquals("black-forest-labs/flux-1.1-pro", chosen[RelayMultimodalCapability.IMAGE_GEN])
        assertEquals("gpt-image-1", chosen[RelayMultimodalCapability.IMAGE_EDIT])
        assertEquals("kling-v2-master", chosen[RelayMultimodalCapability.VIDEO_GEN])
        assertEquals("suno-v4", chosen[RelayMultimodalCapability.MUSIC_GEN])
        assertEquals("cosyvoice-v2", chosen[RelayMultimodalCapability.TTS])
        assertEquals("openai/whisper-large-v3", chosen[RelayMultimodalCapability.ASR])
        assertEquals("mistral-ocr-latest", chosen[RelayMultimodalCapability.OCR])
        assertEquals("text-embedding-3-large", chosen[RelayMultimodalCapability.EMBEDDING])
        assertEquals("BAAI/bge-reranker-v2-m3", chosen[RelayMultimodalCapability.RERANK])
        assertEquals("perplexity/sonar-pro", chosen[RelayMultimodalCapability.WEB_SEARCH])
    }

    @Test
    fun pureChatModelsAndDisabledModelsDoNotTriggerFalsePositives() {
        val models = listOf(
            Model(id = "c1", modelId = "deepseek-chat", displayName = "DeepSeek Chat"),
            Model(id = "c2", modelId = "qwen3-235b-a22b", displayName = "Qwen 3"),
            Model(id = "c3", modelId = "emoji-helper-v1", displayName = "Emoji Helper"),
            Model(id = "c4", modelId = "sora-2", displayName = "Sora 2", isEnabled = false),
        )

        val (caps, chosen) = RelayCapabilityOverrideStore.detectCapabilitiesFromModels(models)

        assertTrue(caps.isEmpty())
        assertTrue(chosen.isEmpty())
    }

    @Test
    fun respectsExplicitModelCapabilityFlagsAndModalities() {
        val models = listOf(
            Model(
                id = "x1",
                modelId = "custom-painter-alpha",
                displayName = "Custom Painter",
                outputModalities = listOf(Model.IMAGE_MODALITY),
                supportsImageEditing = true,
            ),
            Model(
                id = "x2",
                modelId = "custom-motion-alpha",
                displayName = "Custom Motion",
                outputModalities = listOf("video"),
            ),
            Model(
                id = "x3",
                modelId = "custom-melody-alpha",
                displayName = "Custom Melody",
                outputModalities = listOf("music"),
            ),
        )

        val (caps, chosen) = RelayCapabilityOverrideStore.detectCapabilitiesFromModels(models)

        assertTrue(RelayMultimodalCapability.IMAGE_GEN in caps)
        assertTrue(RelayMultimodalCapability.IMAGE_EDIT in caps)
        assertTrue(RelayMultimodalCapability.VIDEO_GEN in caps)
        assertTrue(RelayMultimodalCapability.MUSIC_GEN in caps)
        assertEquals("custom-painter-alpha", chosen[RelayMultimodalCapability.IMAGE_GEN])
        assertEquals("custom-motion-alpha", chosen[RelayMultimodalCapability.VIDEO_GEN])
        assertEquals("custom-melody-alpha", chosen[RelayMultimodalCapability.MUSIC_GEN])
    }

    @Test
    fun mismatchedStoredAccountCannotEnableAnotherProvider() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("nexo_relay_capability_overrides", android.content.Context.MODE_PRIVATE)
        val raw = """{"providerId":"second","enabledCapabilities":["IMAGE_GEN"]}"""
        prefs.edit().putString("relay_caps_first", raw).apply()
        try {
            assertNull(RelayCapabilityOverrideStore.get(context, "first"))
            val loaded = RelayCapabilityOverrideStore.loadAll(context)
            assertFalse("first" in loaded)
            assertFalse("second" in loaded)
        } finally {
            prefs.edit().remove("relay_caps_first").apply()
        }
    }

    @Test
    fun sharedPreferencesRoundTripPersistsSanitizesAndClearsOverrides() {
        val context = RuntimeEnvironment.getApplication()
        val providerId = "relay-oneapi-test"
        RelayCapabilityOverrideStore.clear(context, providerId)
        assertNull(RelayCapabilityOverrideStore.get(context, providerId))

        val saved = RelayCapabilityOverrideStore.save(
            context,
            RelayProviderCapabilities(
                providerId = providerId,
                enabledCapabilities = setOf(
                    RelayMultimodalCapability.IMAGE_GEN,
                    RelayMultimodalCapability.VIDEO_GEN,
                    RelayMultimodalCapability.OCR,
                ),
                capabilityModels = mapOf(
                    RelayMultimodalCapability.IMAGE_GEN to "  flux-pro-1.1  ",
                    RelayMultimodalCapability.VIDEO_GEN to "   ",
                    // Should be stripped because TTS is not enabled
                    RelayMultimodalCapability.TTS to "tts-1",
                ),
                autoDetectedAt = 1_735_000_000_000L,
            ),
        )

        val loaded = RelayCapabilityOverrideStore.get(context, providerId)
        assertNotNull(loaded)
        assertEquals(saved, loaded)
        assertEquals(
            setOf(
                RelayMultimodalCapability.IMAGE_GEN,
                RelayMultimodalCapability.VIDEO_GEN,
                RelayMultimodalCapability.OCR,
            ),
            loaded!!.enabledCapabilities,
        )
        assertEquals(mapOf(RelayMultimodalCapability.IMAGE_GEN to "flux-pro-1.1"), loaded.capabilityModels)
        assertEquals(1_735_000_000_000L, loaded.autoDetectedAt)
        assertTrue(providerId in RelayCapabilityOverrideStore.loadAll(context))

        RelayCapabilityOverrideStore.clear(context, providerId)
        assertNull(RelayCapabilityOverrideStore.get(context, providerId))
    }

    @Test
    fun relayCapabilitiesFlowIntoMediaCandidatesAndConfiguredCapabilitiesOverview() {
        val relay = CustomProviderSetting(
            id = "relay-newapi",
            name = "My NewAPI 中转",
            baseUrl = "https://relay.example.com/v1",
            apiKey = "sk-relay-test-key",
            models = listOf(
                Model(id = "chat-1", modelId = "gpt-4.1", displayName = "GPT-4.1"),
                Model(id = "img-1", modelId = "flux-pro-1.1", displayName = "FLUX Pro 1.1"),
                Model(id = "vid-1", modelId = "sora-2", displayName = "Sora 2"),
                Model(id = "mus-1", modelId = "suno-v4", displayName = "Suno v4"),
            ),
        )
        val openRouter = OpenAiCompatibleProviderSetting(
            id = "openrouter-main",
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            sourceType = ProviderSourceTypes.OPENROUTER,
            apiKey = "sk-or-test-key",
            models = listOf(
                Model(id = "or-chat", modelId = "anthropic/claude-sonnet-4.5", displayName = "Claude Sonnet 4.5"),
            ),
        )

        // Without overrides, non-OpenAI-dedicated relay models do not appear as media candidates.
        assertTrue(OnlineImageGeneration.candidates(listOf(relay), relayOverrides = emptyMap()).isEmpty())
        assertTrue(OnlineVideoGeneration.candidates(listOf(relay), fromImage = false, relayOverrides = emptyMap()).isEmpty())
        assertTrue(OnlineMusicGeneration.candidates(listOf(relay), relayOverrides = emptyMap()).isEmpty())

        val overrides = mapOf(
            relay.id to RelayProviderCapabilities(
                providerId = relay.id,
                enabledCapabilities = setOf(
                    RelayMultimodalCapability.IMAGE_GEN,
                    RelayMultimodalCapability.IMAGE_EDIT,
                    RelayMultimodalCapability.VIDEO_GEN,
                    RelayMultimodalCapability.MUSIC_GEN,
                    RelayMultimodalCapability.TTS,
                    RelayMultimodalCapability.OCR,
                    RelayMultimodalCapability.WEB_SEARCH,
                ),
                capabilityModels = mapOf(
                    RelayMultimodalCapability.IMAGE_GEN to "flux-pro-1.1",
                    RelayMultimodalCapability.IMAGE_EDIT to "gpt-image-1",
                    RelayMultimodalCapability.VIDEO_GEN to "sora-2",
                    RelayMultimodalCapability.MUSIC_GEN to "suno-v4",
                ),
            ),
            openRouter.id to RelayProviderCapabilities(
                providerId = openRouter.id,
                enabledCapabilities = setOf(RelayMultimodalCapability.IMAGE_GEN),
                capabilityModels = mapOf(RelayMultimodalCapability.IMAGE_GEN to "google/imagen-4"),
            ),
        )

        val imageCandidates = OnlineImageGeneration.candidates(listOf(relay, openRouter), edit = false, relayOverrides = overrides)
            .filter(OnlineImageGeneration::candidateValid)
        val editCandidates = OnlineImageGeneration.candidates(listOf(relay), edit = true, relayOverrides = overrides)
            .filter(OnlineImageGeneration::candidateValid)
        val textVideoCandidates = OnlineVideoGeneration.candidates(listOf(relay), fromImage = false, relayOverrides = overrides)
        val imageVideoCandidates = OnlineVideoGeneration.candidates(listOf(relay), fromImage = true, relayOverrides = overrides)
        val musicCandidates = OnlineMusicGeneration.candidates(listOf(relay), relayOverrides = overrides)

        assertEquals(setOf("flux-pro-1.1", "google/imagen-4"), imageCandidates.map { it.model.modelId }.toSet())
        assertEquals(listOf("gpt-image-1"), editCandidates.map { it.model.modelId })
        assertEquals(listOf("sora-2"), textVideoCandidates.map { it.model.modelId })
        assertEquals(listOf("sora-2"), imageVideoCandidates.map { it.model.modelId })
        assertEquals(listOf("suno-v4"), musicCandidates.map { it.model.modelId })

        val overview = ConfiguredCapabilities.accountOverview(
            providers = listOf(relay, openRouter),
            cloud = CloudToolsSettings(),
            web = WebToolsSettings(),
            asr = emptyList(),
            tts = emptyList(),
            relayOverrides = overrides,
            connected = { it.apiKey.isNotBlank() },
        )
        val relayAccount = overview.single { it.id == relay.id }
        val labels = relayAccount.capabilities.filter { it.selectable }.map { it.label }.toSet()
        assertTrue("文本对话" in labels)
        assertTrue("生图" in labels)
        assertTrue("改图" in labels)
        assertTrue("文生视频" in labels)
        assertTrue("图生视频" in labels)
        assertTrue("音乐生成" in labels)
        assertTrue("语音播报" in labels)
        assertTrue("文档 OCR" in labels)
        assertTrue("联网搜索" in labels)
        assertFalse("重排 Rerank" in labels)
    }
}
