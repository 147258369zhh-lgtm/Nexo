package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalTextProviderTest {
    private val request = ProviderRequest(
        ModelConfig(baseUrl = "local://", apiKey = "", model = "fixture", systemPrompt = ""),
        JSONArray().put(JSONObject().put("role", "user").put("content", "hello")), JSONArray(),
    )

    private class Provider(kind: LocalEngineKind, val cancel: Boolean = false) :
        LocalTextProvider<SimpleModelCallControl>(kind, "fixture", "empty") {
        override fun elapsedRealtime() = 0L
        override suspend fun completeSummary(
            request: ProviderRequest, runController: SimpleModelCallControl, onEvent: (ProviderEvent) -> Unit,
        ) = completeSuspend(request, runController, onEvent)

        override suspend fun infer(
            request: ProviderRequest, messages: JSONArray, runController: SimpleModelCallControl, onDelta: (String) -> Unit,
        ): LocalRuntimeCompletion {
            if (cancel) runController.cancel()
            return LocalRuntimeCompletion("answer", 3, 12)
        }
    }

    @Test fun providersKeepImageCapabilitiesAndEmitOneUsageEvent() = runBlocking {
        for (kind in listOf(LocalEngineKind.LITERT_TEXT, LocalEngineKind.GGUF_TEXT, LocalEngineKind.MNN_TEXT)) {
            val provider: ModelProvider<SimpleModelCallControl> = Provider(kind)
            val events = mutableListOf<ProviderEvent>()
            val result = provider.completeSuspend(request, SimpleModelCallControl(), events::add)
            assertEquals(kind.clientId, provider.id)
            assertEquals(kind == LocalEngineKind.LITERT_TEXT, provider.capabilities.imageInput)
            assertEquals("answer", result.assistantMessage.getString("content"))
            assertEquals(3, events.filterIsInstance<ProviderEvent.Usage>().single().usage.outputTokens)
            assertTrue(events.last() is ProviderEvent.Completed)
        }
    }

    @Test fun cancelledEngineCannotPublishALateCompletion() {
        val events = mutableListOf<ProviderEvent>()
        val provider = Provider(LocalEngineKind.GGUF_TEXT, cancel = true)
        assertThrows(CancellationException::class.java) {
            runBlocking { provider.completeSuspend(request, SimpleModelCallControl(), events::add) }
        }
        assertFalse(events.any { it is ProviderEvent.Completed })
    }
}
