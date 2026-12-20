package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.repository.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalModelNativeBenchmarkTest {
    @Test fun builtInFormatsUseTheirProviderWithABoundedToolFreeRequest() = runBlocking {
        for ((runtime, providerId) in bindings) {
            val config = config(providerId)
            val record = record(runtime)
            val result = localModelNativeBenchmark.benchmark(record, config, fake { request, _, onEvent ->
                assertEquals("local-test", request.effectiveConfig.model)
                assertEquals(providerId, request.effectiveConfig.providerId)
                assertFalse(request.effectiveConfig.supportsTools)
                assertEquals(0, request.effectiveTools.length())
                assertEquals("", request.effectiveConfig.systemPrompt)
                assertEquals(16, request.localOutputTokenCeiling())
                assertEquals("user", request.messages.getJSONObject(0).getString("role"))
                onEvent(ProviderEvent.Usage(AgentTokenUsage(outputTokens = 2)))
                ProviderResponse(JSONObject().put("content", "OK").put("finish_reason", "stop"))
            })
            assertEquals(2, result.completionTokens)
            assertTrue(result.latencyMs > 0)
            assertTrue(requireNotNull(result.tokensPerSecond) > 0)
        }
    }

    @Test fun missingOutputCannotBeRecordedAsASuccessfulBenchmark() = runBlocking {
        val failure = runCatching {
            localModelNativeBenchmark.benchmark(record(), config(), fake { _, _, _ ->
                ProviderResponse(JSONObject().put("content", ""))
            })
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test fun staleBindingCannotBenchmarkAnotherModel() = runBlocking {
        val failure = runCatching {
            localModelNativeBenchmark.benchmark(record(), config().copy(model = "another-model"), fake { _, _, _ ->
                error("A stale binding must not invoke a provider")
            })
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test fun leavingBenchmarkCancelsTheNativeOwner() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val blocked = CountDownLatch(1)
        val job = launch {
            localModelNativeBenchmark.benchmark(record(), config(), fake { _, controller, _ ->
                val binding = controller.register { cancelled.set(true); blocked.countDown() }
                try {
                    entered.complete(Unit)
                    blocked.await()
                    controller.throwIfCancelled()
                    error("Cancelled benchmark cannot succeed")
                } finally {
                    binding.close()
                }
            })
        }
        withTimeout(5_000) { entered.await() }
        job.cancelAndJoin()
        assertTrue(cancelled.get())
    }

    private fun record(runtime: LocalModelRuntime = LocalModelRuntime.BUILT_IN_LLAMA_CPP) = LocalModelRecord(
        id = "local-test", displayName = "Test", fileName = "test.gguf", format = LocalModelFormat.GGUF,
        sizeBytes = 1L, sha256 = "0".repeat(64), runtime = runtime,
    )

    private fun config(providerId: String = LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID) = ModelConfig(
        providerId = providerId, baseUrl = "http://127.0.0.1:9380/v1", apiKey = "", model = "local-test",
        systemPrompt = "A benchmark must not inject the user's chat memory.",
    )

    private fun fake(block: (ProviderRequest, AgentRunController, (ProviderEvent) -> Unit) -> ProviderResponse) =
        object : AgentProviderClient {
            override val id = "fake-local"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, false, false, false, false, false)
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit) =
                block(request, runController, onEvent)
        }

    private val bindings = listOf(
        LocalModelRuntime.BUILT_IN_LLAMA_CPP to LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID,
        LocalModelRuntime.BUILT_IN_LITERT_LM to LocalModelRepository.BUILTIN_PROVIDER_ID,
        LocalModelRuntime.BUILT_IN_MNN to LocalModelRepository.BUILTIN_MNN_PROVIDER_ID,
    )
}
