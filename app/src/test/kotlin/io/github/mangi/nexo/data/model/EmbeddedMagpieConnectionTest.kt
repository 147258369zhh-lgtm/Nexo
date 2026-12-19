package io.github.mangi.nexo.data.model

import io.github.mangi.nexo.agent.model.EmbeddedMagpieProcess
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.data.repository.RemoteModelCatalogFilter
import io.github.mangi.nexo.data.repository.RemoteModelCatalogParser
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class EmbeddedMagpieConnectionTest {
    @Test fun relayRequiresPublicHttpsAndValidCredentials() {
        val provider = OpenAiCompatibleProviderSetting("p", "Provider", "https://provider.example/v1",
            apiKey = "fixture", endpointMode = EmbeddedMagpieConnection.MODE)
        assertTrue(provider.hasUsableConnection())
        assertFalse(provider.copy(baseUrl = "http://provider.example/v1").hasUsableConnection())
        assertFalse(provider.copy(baseUrl = "https://127.0.0.1/v1").hasUsableConnection())
        assertFalse(provider.copy(baseUrl = "https://provider.example:8443/v1").hasUsableConnection())
        assertFalse(provider.copy(baseUrl = "https://provider.example/v1?access_token=secret").hasUsableConnection())
        assertFalse(provider.copy(apiKey = "").hasUsableConnection())
        assertFalse(provider.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT).hasUsableConnection())
        val model = Model("id", "m", "Model", customHeaders = listOf(CustomHeader("X-Extra", "x")))
        assertNull(listOf(provider.copy(models = listOf(model))).enabledModel(model.id))
    }

    @Test fun relayOnlyAcceptsVersionedLocalHandshake() {
        val prefix = "NEXO_MAGPIE ${EmbeddedMagpieConnection.REVISION} "
        val line = EmbeddedMagpieProcess.readHandshake("${prefix}127.0.0.1:12001\n".byteInputStream())
        assertEquals(12001, EmbeddedMagpieConnection.portFromHandshake(line))
        listOf("127.0.0.1:012", "127.0.0.1:65536", "localhost:123", "0.0.0.0:123", "127.0.0.1:123/evil").forEach {
            assertNull(EmbeddedMagpieConnection.portFromHandshake(prefix + it))
        }
        assertThrows(IOException::class.java) { EmbeddedMagpieProcess.readHandshake("a".repeat(97).byteInputStream()) }
    }

    @Test fun mediaCatalogIsVisibleButCannotBecomeChatFallback() {
        val provider = OpenAiCompatibleProviderSetting("p", "Provider", "https://provider.example/v1", apiKey = "fixture")
        val models = RemoteModelCatalogParser.parseOpenAiModels("""{"data":[{"id":"whisper-1"},{"id":"qwen-tts"},
            {"id":"wan2.6-t2v"},{"id":"music-2.5"},{"id":"text-embedding-3"},{"id":"standard-chat"}]}""")
        val catalog = RemoteModelCatalogFilter.catalogModels(provider, models, OnlineImageGeneration.supportsOpenAiImageCatalog(provider))
        assertEquals(listOf("whisper-1", "qwen-tts", "wan2.6-t2v", "music-2.5", "standard-chat"), catalog.map(Model::modelId))
        assertEquals(listOf(CatalogCapability.ASR), catalog[0].catalogCapabilities())
        assertEquals(listOf(CatalogCapability.TTS), catalog[1].catalogCapabilities())
        assertEquals(listOf(CatalogCapability.VIDEO), catalog[2].catalogCapabilities())
        assertEquals(listOf(CatalogCapability.MUSIC), catalog[3].catalogCapabilities())
        assertEquals("standard-chat", provider.copy(models = catalog).selectedOrFirstModel(catalog[0].id)?.modelId)
    }
}
