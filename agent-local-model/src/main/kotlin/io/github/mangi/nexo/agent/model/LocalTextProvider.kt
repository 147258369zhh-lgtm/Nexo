package io.github.mangi.nexo.agent.model

import android.os.SystemClock
import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import org.json.JSONArray
import org.json.JSONObject

data class LocalRuntimeCompletion(
    val text: String,
    val tokenCount: Int?,
    val contextTokenCount: Int? = tokenCount,
    val finishReason: String = "stop",
    val metrics: io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics? = null,
)

/** Shared projection, bootstrap, streaming, usage and tool decoding for all embedded text engines. */
abstract class LocalTextProvider<C : ModelCallControl>(
    kind: LocalEngineKind,
    private val format: String,
    private val emptyResponse: String,
) : SuspendingModelProvider<C> {
    final override val id = requireNotNull(kind.clientId)
    final override val capabilities = ProviderCapabilities(
        endpoint = EndpointKind.CHAT_COMPLETIONS,
        streamingText = true,
        streamingToolCalls = true,
        imageInput = kind == LocalEngineKind.LITERT_TEXT,
        toolResultImages = false,
        strictTools = false,
        parallelToolCalls = false,
    )

    protected abstract suspend fun infer(
        request: ProviderRequest,
        messages: JSONArray,
        runController: C,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion

    // Synchronous users may bootstrap tools, but never start an engine on their calling thread.
    final override fun complete(
        request: ProviderRequest,
        runController: C,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = prepare(request, runController, onEvent) { _, _ ->
        throw UnsupportedOperationException("${javaClass.simpleName} requires completeSuspend")
    }

    final override suspend fun completeSuspend(
        request: ProviderRequest,
        runController: C,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse = prepare(request, runController, onEvent) { messages, exposedTools ->
        val config = request.effectiveConfig
        val startedElapsedMs = elapsedRealtime()
        val bridge = LocalModelEventStreamBridge(exposedTools, onEvent, nowMs = ::elapsedRealtime)
        val result = try {
            infer(request, messages, runController, bridge::accept)
        } catch (failure: Throwable) {
            bridge.flushPartial()
            LocalRuntimeFailureTelemetry.emit(
                onEvent = onEvent,
                format = format,
                modelId = config.model,
                failure = failure,
                startedElapsedMs = startedElapsedMs,
                contextWindow = config.knownContextWindow,
            )
            throw failure
        }
        runController.throwIfCancelled()
        var decoded = LocalTextToolProtocol.decode(result.text, exposedTools)
        if (decoded.visibleText.isBlank() && decoded.calls.isEmpty() &&
            decoded.reasoningText.isNotBlank() && result.finishReason == "length"
        ) {
            decoded = decoded.copy(visibleText = "模型在思考时达到输出长度限制，请提高输出长度后重试。")
        }
        if (decoded.visibleText.isBlank() && decoded.calls.isEmpty()) {
            throw AgentModelFailure.stream(JSONObject().put("message", emptyResponse), emptyResponse)
        }
        bridge.finishWithDecoded(decoded)
        val metrics = result.metrics
        AgentTokenUsage(
            contextTokens = result.contextTokenCount,
            inputTokens = metrics?.promptTokens,
            outputTokens = result.tokenCount,
            cachedTokens = metrics?.promptCacheHitTokens,
            billingBasis = AgentBillingTokens.UNKNOWN,
            localRuntime = metrics,
        ).takeUnless(AgentTokenUsage::isEmpty)?.let { onEvent(ProviderEvent.Usage(it)) }
        finish(decoded, result.finishReason, onEvent)
    }

    protected open fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()

    private inline fun prepare(
        request: ProviderRequest,
        runController: C,
        noinline onEvent: (ProviderEvent) -> Unit,
        generate: (JSONArray, Set<String>) -> ProviderResponse,
    ): ProviderResponse {
        runController.throwIfCancelled()
        val config = request.effectiveConfig
        require(config.model.isNotBlank()) { "本地模型记录 ID 为空" }
        onEvent(ProviderEvent.RequestStarted)
        onEvent(ProviderEvent.ResponseHeaders(200))
        val tools = request.effectiveTools
        val (messages, exposedTools) = LocalTextToolProtocol.projectMessages(
            source = request.messages,
            tools = tools,
            contextWindow = config.knownContextWindow,
        )
        runController.throwIfCancelled()
        val call = LocalTextToolProtocol.bootstrapCall(request.messages, tools)
            ?: return generate(messages, exposedTools)
        val decoded = LocalTextToolProtocol.Decoded("", listOf(call), exposedTools)
        onEvent(ProviderEvent.BlockStart(AssistantBlockKind.TEXT, 0))
        LocalTextToolProtocol.emitCalls(decoded.calls, decoded.visibleText, onEvent = onEvent)
        return finish(decoded, "stop", onEvent)
    }

    private fun finish(
        decoded: LocalTextToolProtocol.Decoded,
        finishReason: String,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        val assistant = LocalTextToolProtocol.assistantMessage(decoded, finishReason)
        onEvent(ProviderEvent.Completed(assistant.optString("finish_reason")))
        return ProviderResponse(assistant)
    }
}
