package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.mergeCumulative
import io.github.mangi.nexo.data.repository.LocalModelPerformanceResult
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.LocalModelRuntime
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** Built-in loopback addresses are provider markers, not listening HTTP servers. */
internal object LocalModelNativeBenchmark {
    suspend fun benchmark(
        record: LocalModelRecord,
        config: ModelConfig,
        provider: AgentProviderClient = BudgetedAgentProvider.wrap(ProviderClientFactory.getClient(config)),
    ): LocalModelPerformanceResult {
        val expectedProvider = when (record.runtime) {
            LocalModelRuntime.BUILT_IN_LLAMA_CPP -> LocalModelRepository.BUILTIN_GGUF_PROVIDER_ID
            LocalModelRuntime.BUILT_IN_LITERT_LM -> LocalModelRepository.BUILTIN_PROVIDER_ID
            LocalModelRuntime.BUILT_IN_MNN -> LocalModelRepository.BUILTIN_MNN_PROVIDER_ID
            else -> error("该模型不是内置文本模型")
        }
        require(config.providerId == expectedProvider && config.model == record.id) {
            "测速模型绑定不一致，请重新接入该本地模型"
        }
        val request = ProviderRequest(
            config = config.copy(systemPrompt = "", supportsTools = false, supportsImageInput = false,
                hostedWebSearchEnabled = false, thinkingEnabled = false),
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with exactly: OK")),
            tools = JSONArray(),
            purpose = ProviderRequestPurpose.MEMORY_EXTRACTION,
            contextOutputTokenCeiling = 16,
        )
        return withTimeout(90_000) {
            coroutineScope {
                val controller = AgentRunController()
                // Cancel the native owner immediately on the cancelling thread. Dispatching this
                // finally block can let an interrupted provider unregister before it is cancelled.
                val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { controller.cancel() }
                }
                try {
                    // The controller owns cancellation of native decoding and queued resources.
                    // Interrupting this thread first can bypass that cancellation handshake.
                    withContext(Dispatchers.IO) {
                        val started = System.nanoTime()
                        var usage: AgentTokenUsage? = null
                        val response = provider.completeSuspend(request, controller) { event ->
                            if (event is ProviderEvent.Usage) {
                                usage = usage?.mergeCumulative(event.usage) ?: event.usage
                            }
                        }
                        controller.throwIfCancelled()
                        require(response.assistantMessage.optString("content").isNotBlank()) {
                            "本地模型测速没有返回文本"
                        }
                        val elapsed = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                        AgentRunMetricsStore.recordUtilityModelUsage(
                            prices = ::AgentTokenPriceStore,
                            operation = "local_benchmark",
                            providerId = config.providerId,
                            modelId = record.id,
                            modelName = record.displayName.ifBlank { record.id },
                            usage = usage,
                            durationMs = elapsed,
                            succeeded = true,
                        )
                        val tokens = usage?.outputTokens?.takeIf { it > 0 }
                        val metrics = usage?.localRuntime
                        LocalModelPerformanceResult(
                            latencyMs = elapsed,
                            completionTokens = tokens,
                            tokensPerSecond = usage?.localRuntime?.tokensPerSecond?.takeIf { it.isFinite() && it > 0 }
                                ?: tokens?.let { it.toDouble() * 1000.0 / elapsed },
                            requestedBackend = record.runtimeSettings.backend.name,
                            actualBackend = metrics?.backend?.name?.takeUnless { it == "UNKNOWN" },
                            firstTokenMs = metrics?.firstTokenMs,
                            prefillMs = metrics?.prefillMs,
                            decodeMs = metrics?.decodeMs,
                            engineLoadMs = metrics?.loadMs,
                        )
                    }
                } catch (failure: Exception) {
                    // Native providers report their own cancellation exception. Preserve the
                    // coroutine's cancellation so leaving the screen cannot become a failure.
                    currentCoroutineContext().ensureActive()
                    throw failure
                } finally {
                    controller.cancel()
                    cancellation.cancel()
                }
            }
        }
    }
}
