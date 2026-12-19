package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig

import io.github.mangi.nexo.agent.model.*
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalInferenceSchedulingTest {
    @Test fun localProviderWrapperPreemptsOnlyBackgroundConsolidationAndReleasesTheEngine() = runBlocking {
        val entered = CountDownLatch(1); val released = CountDownLatch(1); val calls = AtomicInteger()
        val provider = BudgetedAgentProvider.wrap(object : AgentProviderClient {
            override val id = "llama_cpp_gguf_builtin"
            override val capabilities = OpenAiChatCompletionsProvider.capabilities
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                if (calls.incrementAndGet() == 1) {
                    val binding = runController.register { released.countDown() }
                    try { entered.countDown(); check(released.await(3, TimeUnit.SECONDS)); runController.throwIfStopped() }
                    finally { binding.close() }
                }
                return ProviderResponse(JSONObject().put("content", "ready").put("finish_reason", "stop"))
            }
        })
        val background = controller("background", RunSource.NOTE_CONSOLIDATION)
        val foreground = controller("foreground", RunSource.CHAT)
        val request = ProviderRequest(ModelConfig(baseUrl = "http://localhost", apiKey = "", model = "model", systemPrompt = ""),
            org.json.JSONArray(), org.json.JSONArray())
        val work = async(Dispatchers.IO) { runCatching { provider.complete(request, background) {} } }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val reply = withContext(Dispatchers.IO) { provider.complete(request, foreground) {} }
            assertEquals("ready", reply.assistantMessage.getString("content"))
            assertEquals("RESOURCE_YIELD", (withTimeout(3000) { work.await() }.exceptionOrNull() as AgentModelFailure).code)
            assertFalse(foreground.isCancelled)
            assertEquals(2, calls.get())
            assertEquals(0, LocalInferenceScheduling.snapshot().getJSONArray("queued").length())
            assertFalse(LocalInferenceScheduling.snapshot().has("activeRunId"))
        } finally { background.cancel(); foreground.cancel(); work.cancelAndJoin() }
    }

    private fun controller(id: String, source: RunSource) = AgentRunController().also {
        it.bindExecutionIdentity(RunRequest(RunId(id), source, RunMode.TASK, HostId("native-android")))
    }

    @Test fun manualWarmupWaitsForRealProviderGenerationAndQueuedCancellationReleasesItsSlot() = runBlocking {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val controller = controller("active", RunSource.CHAT)
        val provider = BudgetedAgentProvider.wrap(object : AgentProviderClient {
            override val id = "llama_cpp_gguf_builtin"
            override val capabilities = OpenAiChatCompletionsProvider.capabilities
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
                return ProviderResponse(JSONObject().put("content", "done"))
            }
        })
        val request = ProviderRequest(ModelConfig(baseUrl = "http://localhost", apiKey = "", model = "active-model", systemPrompt = ""),
            org.json.JSONArray(), org.json.JSONArray())
        val generation = async(Dispatchers.IO) { provider.complete(request, controller) {} }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        var nativeEntered = false
        val warmup = async { LocalInferenceScheduling.warmUp("warming-model", automatic = false) { nativeEntered = true } }
        try {
            withTimeout(2_000) {
                while (LocalInferenceScheduling.snapshot().getJSONArray("queued").length() == 0) delay(5)
            }
            assertFalse(nativeEntered)
            assertEquals("active-model", LocalInferenceScheduling.snapshot().getString("activeModelId"))
            warmup.cancel()
            withTimeout(2_000) { warmup.join() }
            assertFalse(nativeEntered)
            assertEquals(0, LocalInferenceScheduling.snapshot().getJSONArray("queued").length())
            assertFalse(controller.isCancelled)
            release.countDown(); withTimeout(2_000) { generation.await() }
            assertEquals("ready", LocalInferenceScheduling.warmUp("next", automatic = false) { "ready" })
        } finally { release.countDown(); controller.cancel(); warmup.cancelAndJoin(); generation.cancelAndJoin() }
    }

    @Test fun foregroundRequestPreemptsAutomaticWarmupThroughItsActualCoroutineCancellation() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val warmup = async { runCatching {
            LocalInferenceScheduling.warmUp("warming-model", automatic = true) { entered.complete(Unit); awaitCancellation() }
        } }
        try {
            withTimeout(2_000) { entered.await() }
            val foreground = controller("foreground", RunSource.CHAT)
            val value = withContext(Dispatchers.IO) { LocalInferenceScheduling.execute(foreground, "chat-model") { "reply" } }
            assertEquals("reply", value)
            val failure = withTimeout(2_000) { warmup.await() }.exceptionOrNull()
            assertEquals("RESOURCE_YIELD", (failure as AgentModelFailure).code)
            assertFalse(foreground.isCancelled)
        } finally { warmup.cancelAndJoin() }
    }
}
