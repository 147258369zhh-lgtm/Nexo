package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.mangi.nexo.data.provider.OfficialModelCatalog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderBatchBTest {
    @Test
    fun customRelayCatalogPullInfersMissingCapabilitiesWithoutOverwritingExplicitFlags() {
        val relay = CustomProviderSetting(
            id = "relay-1",
            name = "Relay",
            baseUrl = "https://relay.example.com/v1",
            apiKey = "sk-test",
        )
        val parsed = RemoteModelCatalogParser.parseOpenAiModels(
            """
            {
              "data": [
                {"id": "explicit-ctx", "context_window": 256000},
                {"id": "claude-sonnet-4-5"},
                {"id": "deepseek-r1"},
                {"id": "my-private-model"},
                {"id": "locked-model", "tool_call": false, "reasoning": false, "vision": false, "input_modalities": ["text"]}
              ]
            }
            """.trimIndent(),
        )
        val enriched = OfficialModelCatalog.enrich(relay, parsed).associateBy { it.modelId }

        val claude = enriched.getValue("claude-sonnet-4-5")
        assertEquals(200_000, claude.contextWindow)
        assertTrue(claude.supportsTools)
        assertTrue(claude.supportsReasoning)
        assertTrue(claude.supportsVision)

        val deepseek = enriched.getValue("deepseek-r1")
        assertEquals(131_072, deepseek.contextWindow)
        assertTrue(deepseek.supportsTools)
        assertTrue(deepseek.supportsReasoning)

        val unknown = enriched.getValue("my-private-model")
        assertEquals(256_000, unknown.contextWindow)
        assertTrue(unknown.supportsTools)

        val locked = enriched.getValue("locked-model")
        assertFalse(locked.supportsTools)
        assertFalse(locked.supportsReasoning)
        assertFalse(locked.supportsVision)
    }

    @Test
    fun selectingDefaultVideoModelAutoEnablesCloudTools() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(app)
        SettingsDataStore.init(app)
        ProviderRepository.init(app, testProviderApiKeyCipher())
        try {
            val added = ProviderRepository.addProvider(
                CustomProviderSetting(
                    id = "bailian-video-test",
                    name = "Bailian",
                    baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                    apiKey = "sk-test",
                    models = listOf(
                        Model(
                            id = "wan-t2v",
                            modelId = "wan2.7-t2v",
                            displayName = "Wan 2.7",
                            outputModalities = listOf("video"),
                        ),
                    ),
                ),
            )
            val addedModelId = added.models.single().id
            SettingsDataStore.updateCloudToolsSettings { it.copy(enabled = false, defaultVideoGeneration = null) }

            CloudToolsSettingsRepository.setDefaultVideoModel(
                fromImage = false,
                binding = VideoModelBinding(providerId = added.id, modelId = addedModelId),
            )
            val updated = CloudToolsSettingsRepository.settings()
            assertTrue(updated.enabled)
            assertEquals(addedModelId, updated.defaultVideoGeneration?.modelId)
        } finally {
            NexoDatabase.closeForTests()
        }
    }

    @Test
    fun featuredLocalModelCatalogKeepsCuratedModelsAndDropsSupersededOnes() {
        val ids = LocalModelPreset.featured.map { it.id }.toSet()
        assertTrue(LocalModelPreset.Qwen3DynamicInt4.id in ids)
        assertTrue(LocalModelPreset.Gemma4E2B.id in ids)
        assertTrue(LocalModelPreset.SenseVoiceOnnx.id in ids)
        assertTrue(LocalModelPreset.KokoroOnnx.id in ids)
        assertTrue(LocalModelPreset.EmbeddingGemma2.id in ids)

        assertFalse(LocalModelPreset.Qwen25Small.id in ids)
        assertFalse(LocalModelPreset.Gemma3OneBInt4.id in ids)
        assertFalse(LocalModelPreset.MoonshineTiny.id in ids)
    }
}
