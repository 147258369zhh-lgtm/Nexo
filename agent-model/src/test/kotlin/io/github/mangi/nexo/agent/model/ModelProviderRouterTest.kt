package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderTypes
import org.junit.Assert.*
import org.junit.Test

class ModelProviderRouterTest {
    private class Client(override val id: String) : ModelProvider<SimpleModelCallControl> {
        override val capabilities get() = error("routing cannot inspect transport capabilities")
        override fun complete(request: ProviderRequest, runController: SimpleModelCallControl,
            onEvent: (ProviderEvent) -> Unit): ProviderResponse = error("unexpected transport")
        override suspend fun completeSummary(request: ProviderRequest, runController: SimpleModelCallControl,
            onEvent: (ProviderEvent) -> Unit): ProviderResponse = error("unexpected summary")
    }

    private val clients = listOf("litert", "gguf", "mnn", "chat", "responses", "anthropic", "gemini", "vertex")
        .associateWith(::Client)
    private val router = ModelProviderRouter(
        liteRt = { clients.getValue("litert") },
        gguf = { clients.getValue("gguf") },
        mnn = { clients.getValue("mnn") },
        chat = { clients.getValue("chat") },
        responses = { clients.getValue("responses") },
        anthropic = { clients.getValue("anthropic") },
        gemini = { clients.getValue("gemini") },
        vertex = { clients.getValue("vertex") },
    )
    private val config = ModelConfig(baseUrl = "", apiKey = "", model = "fixture", systemPrompt = "")

    @Test fun onlyReservedProviderIdsAndExactClientsQualifyAsEmbedded() {
        val local = config.copy(providerId = LocalEngineKind.BUILTIN_GGUF_PROVIDER_ID)
        assertTrue(router.isEmbeddedClient(local, clients.getValue("gguf")))
        assertFalse(router.isEmbeddedClient(local, Client("gguf")))
        val clientId = config.copy(providerId = LocalEngineKind.CLIENT_GGUF)
        assertFalse(router.isEmbeddedClient(clientId, clients.getValue("gguf")))
        assertSame(clients.getValue("chat"), router.getClient(clientId))
        assertThrows(IllegalStateException::class.java) { router.getClient(config.copy(providerId = "package-ai-old")) }
    }

    @Test fun relayModeWinsOverSubscriptionAndSubscriptionWinsOverProviderType() {
        val connected = config.copy(providerType = ProviderTypes.ANTHROPIC, authMode = ProviderAuthModes.OPENAI_CHATGPT)
        assertSame(clients.getValue("responses"), router.getClient(connected))
        for (mode in listOf(EmbeddedMagpieConnection.MODE, EmbeddedMagpieConnection.GATEWAY_MODE)) {
            assertSame(clients.getValue("chat"), router.getClient(connected.copy(openAiEndpointMode = mode)))
        }
        assertSame(clients.getValue("responses"), router.getClient(config.copy(openAiEndpointMode = OpenAiEndpointMode.RESPONSES)))
    }

    @Test fun geminiDoesNotGuessUnknownEndpointModes() {
        val gemini = config.copy(providerType = ProviderTypes.GEMINI)
        assertSame(clients.getValue("gemini"), router.getClient(gemini))
        for (mode in listOf(GeminiEndpointMode.VERTEX_EXPRESS, GeminiEndpointMode.VERTEX_STANDARD)) {
            assertSame(clients.getValue("vertex"), router.getClient(gemini.copy(geminiEndpointMode = mode)))
        }
        assertThrows(IllegalStateException::class.java) { router.getClient(gemini.copy(geminiEndpointMode = "unknown")) }
    }
}
