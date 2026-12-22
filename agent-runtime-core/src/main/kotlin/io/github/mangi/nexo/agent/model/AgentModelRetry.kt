package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.data.model.ProviderAuthModes

/** Maps application provider configuration, cancellation and run events to the model retry owner. */
class AgentModelRetry(
    private val waitBeforeRetry: suspend (ModelRunControl, Long) -> Unit = { controller, delay ->
        controller.awaitRetryDelaySuspend(delay)
    },
) {
    suspend fun <C : ModelRunControl> complete(
        initialRound: Int,
        request: ProviderRequest,
        provider: ModelProvider<C>,
        controller: C,
        onEvent: (AgentEvent) -> Unit,
        onProviderEvent: (Int, ProviderEvent) -> Unit,
        discardAttemptReasoning: () -> Unit,
        recordAttempt: (String) -> Unit = {},
    ): ModelRequestRetry.Result {
        val attempts = io.github.mangi.nexo.application.diagnostics.RequestAttemptLog(
            request.requestId, provider.id, request.effectiveConfig.model, recordAttempt,
        )
        return ModelRequestRetry.complete(
            initialRound = initialRound,
            purpose = request.purpose,
            thinkingRecovery = request.thinkingRecovery,
            useRelayEmptyCompletionHandling = { isRelayRequest(request, provider) },
            throwIfCancelled = controller::throwIfCancelled,
            waitBeforeRetry = { waitBeforeRetry(controller, it) },
            onRoundStarted = { onEvent(AgentEvent.RoundStarted(it, request.messages.length())) },
            onRetryScheduled = {
                onEvent(AgentEvent.ModelRetryScheduled(it.round, it.retry, it.maxRetries, it.delayMs.toInt(), it.code))
            },
            onProviderEvent = onProviderEvent,
            discardAttemptReasoning = discardAttemptReasoning,
            reserveRetry = controller::reserveModelRetry,
        ) { options, emit ->
            val attemptRequest = if (options.adaptiveThinking || options.emptyCompletionReplay) {
                request.copy(
                    retryWithAnthropicAdaptiveThinking = request.retryWithAnthropicAdaptiveThinking || options.adaptiveThinking,
                    isEmptyCompletionReplay = request.isEmptyCompletionReplay || options.emptyCompletionReplay,
                )
            } else request
            try {
                val routed = attemptRequest.copy(
                    onGatewayRetry = options.nextTransport,
                    onModelSwitch = { switch ->
                        onEvent(AgentEvent.ModelRetryScheduled(
                            options.round(), switch.index, switch.count, 0, "fallback_" + switch.reason,
                            switch.fromProvider, switch.fromModel, switch.toProvider, switch.toModel, switch.retryAfterMs,
                        ))
                    },
                )
                provider.completeSuspend(routed, controller) { event ->
                    // A nested send may be rejected by the run budget before it reaches the wire.
                    if (event == ProviderEvent.RequestStarted) {
                        emit(event)
                        attempts.event(event)
                    } else {
                        attempts.event(event)
                        emit(event)
                    }
                }.also { attempts.finish(null) }
            } catch (failure: Throwable) {
                attempts.finish(failure)
                throw failure
            }
        }
    }

    private fun isRelayRequest(request: ProviderRequest, provider: ModelProvider<*>): Boolean {
        val config = request.effectiveConfig
        return RelayEmptyCompletion.appliesTo(
            purpose = request.purpose,
            usesApiKeyAuth = config.authMode == ProviderAuthModes.API_KEY,
            model = config.model,
            providerId = config.providerId,
            baseUrl = config.baseUrl,
            endpoint = provider.capabilities.endpoint,
        )
    }
}
