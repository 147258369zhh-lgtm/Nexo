package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalDocumentExtractionTest {
    private val base = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "fixture", systemPrompt = "")
    private val enabled = base.copy(externalDocumentExtractionEnabled = true, externalDocumentCloudAuthorized = true)
    private val call = AgentToolProtocol.ToolCall("call", "fetch_url", "{}")
    private val original = AgentToolProtocol.ToolResult("external text ".repeat(700), publicDocument = true)
    private val control = SimpleModelCallControl()

    private class FakeProvider(var reply: JSONObject) : ModelProvider<SimpleModelCallControl> {
        override val id = "fake"
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, false, false, false, false, false, false)
        var calls = 0
        var observed: ProviderRequest? = null
        override fun complete(request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
            calls++
            observed = request
            return ProviderResponse(reply)
        }
        override suspend fun completeSummary(request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit) =
            complete(request, runController, onEvent)
    }

    @Test fun explicitCloudOptInUsesToolFreePlainTextRequest() = runBlocking {
        val provider = FakeProvider(JSONObject().put("content", "fact").put("finish_reason", "stop"))
        val result = ExternalDocumentExtraction.extract(enabled, provider, control, call, original, false, false)
        assertEquals("fact", result.content)
        val request = provider.observed!!
        assertEquals(0, request.effectiveTools.length())
        assertFalse(request.effectiveConfig.hostedWebSearchEnabled)
        assertEquals("", request.effectiveConfig.extraBodyJson)
        assertEquals(ProviderRequestPurpose.TRANSCRIPT_REFINE, request.purpose)
    }

    @Test fun disabledPrivateAndLocalCasesDoNotSend() = runBlocking {
        val provider = FakeProvider(JSONObject())
        for ((config, sensitive, local) in listOf(
            Triple(base, false, false), Triple(enabled.copy(externalDocumentCloudAuthorized = false), false, false),
            Triple(enabled, true, false), Triple(enabled, false, true),
            Triple(enabled.copy(providerId = "nexo-local-model-runtime-gguf"), false, false),
        )) {
            assertEquals(original, ExternalDocumentExtraction.extract(config, provider, control, call, original, sensitive, local))
        }
        val unknown = original.copy(publicDocument = false)
        assertEquals(unknown, ExternalDocumentExtraction.extract(enabled, provider, control, call, unknown, false, false))
        assertEquals(0, provider.calls)
    }

    @Test fun weakOrToolCallingModelKeepsOriginal() = runBlocking {
        val provider = FakeProvider(JSONObject().put("content", "").put("finish_reason", "stop"))
        assertEquals(original, ExternalDocumentExtraction.extract(enabled, provider, control, call, original, false, false))
        provider.reply = JSONObject().put("content", "incomplete").put("finish_reason", "length")
        assertEquals(original, ExternalDocumentExtraction.extract(enabled, provider, control, call, original, false, false))
        provider.reply = JSONObject().put("finish_reason", "tool_calls").put("tool_calls", JSONArray().put(
            JSONObject().put("id", "bad").put("type", "function").put("function", JSONObject().put("name", "bad").put("arguments", "{}"))))
        assertEquals(original, ExternalDocumentExtraction.extract(enabled, provider, control, call, original, false, false))
        assertTrue(provider.calls == 3)
    }
}
