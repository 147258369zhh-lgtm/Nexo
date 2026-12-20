package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.VertexEndpoint
import io.github.mangi.nexo.data.db.ProviderWithModels
import io.github.mangi.nexo.data.db.toDomain
import io.github.mangi.nexo.data.db.toEntity
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.application.model.ProviderConfigDraft
import io.github.mangi.nexo.application.model.toProvider
import io.github.mangi.nexo.application.model.withGeminiMode
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class VertexProviderSettingsTest {
    @Test fun projectModeAndBaseSurviveEntityBackupAndDraftRoundTrip() {
        val studio = GeminiProviderSetting("test", "Gemini", baseUrl = "https://proxy.example.invalid/v1beta", apiKey = "studio-key",
            customHeaders = listOf(CustomHeader("X-Tenant", "studio-tenant")))
        val draft = ProviderConfigDraft.from(studio).withGeminiMode(GeminiEndpointMode.VERTEX_STANDARD)
        assertEquals("", draft.apiKey)
        assertTrue(draft.headers.isEmpty())
        val standard = draft.copy(vertexProject = "my-cloud-project", vertexLocation = "global", apiKey = "cloud-key")
            .toProvider(studio) as GeminiProviderSetting
        assertEquals(VertexEndpoint.standardBase("my-cloud-project", "global"), standard.baseUrl)
        val backup = Json.encodeToString(NexoBackupProvider.serializer(), NexoBackupProvider(standard.toEntity()))
        assertFalse(backup.contains(standard.apiKey))
        val stored = ProviderWithModels(Json.decodeFromString(NexoBackupProvider.serializer(), backup).provider, emptyList())
        assertEquals(standard.copy(apiKey = ""), stored.toDomain())
        val restored = stored.toDomain(apiKey = standard.apiKey)
        assertEquals(standard, restored)
        assertEquals("my-cloud-project", ProviderConfigDraft.from(restored).vertexProject)
        assertEquals(standard, ProviderConfigDraft.from(restored).toProvider(restored))
        assertEquals("", ProviderConfigDraft.from(standard).withGeminiMode(GeminiEndpointMode.VERTEX_EXPRESS).apiKey)
        assertFalse(RemoteModelCatalog(emptyList(), standard, null).matches(standard.copy(geminiEndpointMode = "")))
    }

    @Test fun oldBlankEndpointRemainsStudio() {
        val old = GeminiProviderSetting("legacy", "Gemini", apiKey = "legacy-key")
        val restored = ProviderWithModels(old.toEntity().copy(endpointMode = ""), emptyList()).toDomain(apiKey = old.apiKey)
        assertEquals(old, restored)
    }
}
