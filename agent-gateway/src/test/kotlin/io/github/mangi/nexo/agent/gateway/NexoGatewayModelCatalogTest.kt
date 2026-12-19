package io.github.mangi.nexo.agent.gateway

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

class NexoGatewayModelCatalogTest {
    @Test fun routesPreserveOrderDeduplicateAndSkipDisabledEntries() {
        val chat = Model("chat-row", "chat-v1", "Chat")
        val image = Model("image-row", "paint", "", outputModalities = listOf(Model.IMAGE_MODALITY))
        val provider = OpenAiCompatibleProviderSetting(
            id = "p", name = "Provider", baseUrl = "https://example.org", apiKey = "fixture",
            models = listOf(chat, chat.copy(displayName = "duplicate"), image, chat.copy(modelId = "off", isEnabled = false)),
        )
        val sources = listOf(provider.copy(id = "off", isEnabled = false), provider, provider.copy(id = "empty", apiKey = ""))
        val text = NexoGatewayModelCatalog.chatRoutes(sources).single()
        assertEquals("p/chat-v1", text.id)
        assertEquals("Chat", text.name)
        val media = NexoGatewayModelCatalog.mediaRoutes(sources).single()
        assertEquals("p/paint", media.id)
        assertEquals("paint", media.name)
    }
}
