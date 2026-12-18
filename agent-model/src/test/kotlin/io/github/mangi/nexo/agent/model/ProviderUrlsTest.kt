package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderUrlsTest {
    @Test
    fun anthropicRoutesReuseVersionAndPreserveProxyPrefix() {
        for (root in listOf("https://provider.example", "https://proxy.example/tenant/v1/anthropic", "https://proxy.example/v10")) {
            for (suffix in listOf("", "/", "/v1", "/v1/", "/v1/messages", "/v1/models/")) {
                assertEquals("$root/v1/messages", ProviderUrls.anthropicMessagesUrl(root + suffix))
                assertEquals("$root/v1/models", ProviderUrls.anthropicModelsUrl(root + suffix))
            }
        }
        assertEquals("https://p.example/v1/models?beta=1",
            ProviderUrls.anthropicModelsUrl("https://p.example/v1/messages?beta=1"))
    }

    @Test
    fun acceptsAnAlreadySpecifiedOpenAiEndpointPath() {
        assertEquals(
            "http://114.28.145.65:23333/v1/chat/completions",
            ProviderUrls.openAiChatCompletionsUrl("http://114.28.145.65:23333/v1/chat/completions"),
        )
        assertEquals(
            "http://114.28.145.65:23333/v1/models",
            ProviderUrls.openAiModelsUrl("http://114.28.145.65:23333/v1/models/"),
        )
        assertEquals(
            "http://114.28.145.65:23333/v1/chat/completions",
            ProviderUrls.openAiChatCompletionsUrl("http://114.28.145.65:23333/v1"),
        )
        assertEquals(
            "http://114.28.145.65:23333/v1/models",
            ProviderUrls.openAiModelsUrl("http://114.28.145.65:23333/v1"),
        )
        assertEquals(
            "http://114.28.145.65:23333/v1/responses",
            ProviderUrls.openAiResponsesUrl("http://114.28.145.65:23333/v1"),
        )
    }

    @Test
    fun appendsProviderSpecificPathsToRootBaseUrl() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            ProviderUrls.openAiChatCompletionsUrl("https://api.openai.com/v1/")
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            ProviderUrls.openAiModelsUrl("https://api.openai.com/v1")
        )
        assertEquals(
            "https://api.openai.com/v1/responses",
            ProviderUrls.openAiResponsesUrl("https://api.openai.com/v1/")
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            ProviderUrls.anthropicMessagesUrl("https://api.anthropic.com/")
        )
        assertEquals(
            "https://api.anthropic.com/v1/models",
            ProviderUrls.anthropicModelsUrl("https://api.anthropic.com")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/interactions",
            ProviderUrls.geminiInteractionsUrl(" https://generativelanguage.googleapis.com/v1beta/ "),
        )
        assertEquals(
            "https://proxy.invalid/google/v1beta/models",
            ProviderUrls.geminiModelsUrl("https://proxy.invalid/google/v1beta/"),
        )
    }
}
