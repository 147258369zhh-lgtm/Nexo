package io.github.mangi.nexo.agent.model

/** Owns one logical model request and any retries before a complete response is returned. */
object ModelRequestRetry {
    data class Result(val round: Int, val response: ProviderResponse)

    data class AttemptOptions(
        val adaptiveThinking: Boolean,
        val emptyCompletionReplay: Boolean,
        val round: () -> Int,
        val nextTransport: () -> Unit,
    )

    data class ScheduledRetry(
        val round: Int,
        val retry: Int,
        val maxRetries: Int,
        val delayMs: Long,
        val code: String,
    )

    suspend fun complete(
        initialRound: Int,
        purpose: ProviderRequestPurpose,
        useRelayEmptyCompletionHandling: () -> Boolean,
        throwIfCancelled: () -> Unit,
        waitBeforeRetry: suspend (Long) -> Unit,
        onRoundStarted: (Int) -> Unit,
        onRetryScheduled: (ScheduledRetry) -> Unit,
        onProviderEvent: (Int, ProviderEvent) -> Unit,
        discardAttemptReasoning: () -> Unit,
        reserveRetry: () -> Unit = {},
        thinkingRecovery: Boolean = false,
        completeAttempt: suspend (AttemptOptions, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): Result {
        var round = initialRound
        var retries = 0
        var adaptiveThinking = false
        var replayedEmpty = false
        while (true) {
            throwIfCancelled()
            onRoundStarted(round)
            var hostedToolStarted = false
            var callbackFailed = false
            var businessOutputStarted = false
            var explicitlyFiltered = false
            var transportRequests = 0
            var httpCode: Int? = null
            var observedThinking = false
            try {
                val options = AttemptOptions(adaptiveThinking, replayedEmpty, { round }) {
                    throwIfCancelled()
                    if (hostedToolStarted || explicitlyFiltered) throw AgentModelFailure(
                        "MODEL_REPLAY_BLOCKED", false, "上游已执行工具或拦截请求，已阻止自动重发。",
                    )
                    // Each alternate has its own reservation and round. Same-model retry limits
                    // only apply to retries of the same endpoint, never to distinct candidates.
                    transportRequests = 0
                    businessOutputStarted = false
                    httpCode = null
                    discardAttemptReasoning()
                    onRoundStarted(++round)
                }
                val response = completeAttempt(options) { event ->
                    if (event == ProviderEvent.RequestStarted) observedThinking = false
                    if ((event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.THINKING && event.delta.isNotBlank()) ||
                        (event is ProviderEvent.BlockEnd && event.kind == AssistantBlockKind.THINKING && event.content.isNotBlank()) ||
                        (event is ProviderEvent.Usage && (event.usage.reasoningTokens ?: 0) > 0)
                    ) observedThinking = true
                    if (event is ProviderEvent.HostedToolStarted || event is ProviderEvent.HostedToolFinished) {
                        hostedToolStarted = true
                    }
                    if (event == ProviderEvent.RequestStarted) {
                        if (transportRequests > 0) {
                            throwIfCancelled()
                            if (businessOutputStarted || hostedToolStarted || explicitlyFiltered) {
                                throw AgentModelFailure("MODEL_REPLAY_BLOCKED", false, "请求已有结果，已阻止自动重发。")
                            }
                            if (!purpose.allowsAutomaticRetry || retries >= configuredDefaultMaxRetries.coerceIn(0, 10)) {
                                throw AgentModelFailure("MODEL_RETRY_LIMIT", false, "已达到本次请求的重试上限。")
                            }
                            reserveRetry()
                            retries++
                        }
                        transportRequests++
                    }
                    if (event is ProviderEvent.ResponseHeaders) httpCode = event.httpCode
                    if (RelayEmptyCompletion.hasBusinessOutput(event)) businessOutputStarted = true
                    if (event is ProviderEvent.Completed &&
                        AssistantStopReason.fromWireValue(event.reason) == AssistantStopReason.CONTENT_FILTER
                    ) explicitlyFiltered = true
                    try {
                        onProviderEvent(round, event)
                    } catch (failure: Exception) {
                        callbackFailed = true
                        throw failure
                    }
                }
                if (httpCode == 200 && useRelayEmptyCompletionHandling() &&
                    RelayEmptyCompletion.isEmpty(response) &&
                    !RelayEmptyCompletion.deferToThinkingRecovery(purpose, response, thinkingRecovery, observedThinking)
                ) {
                    throw AgentModelFailure(
                        "MODEL_EMPTY_RESPONSE",
                        retries == 0 && transportRequests == 1 && !businessOutputStarted && !explicitlyFiltered,
                        "模型服务商返回了空回复，请稍后重试。",
                    )
                }
                return Result(round, response)
            } catch (failure: Exception) {
                throwIfCancelled()
                if (failure is java.util.concurrent.CancellationException || failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || callbackFailed || Thread.currentThread().isInterrupted) throw failure
                val classified = AgentModelFailure.transport(failure) ?: throw failure
                if (explicitlyFiltered) throw AgentModelFailure.contentFilter()
                if (hostedToolStarted || replayedEmpty || businessOutputStarted) throw AgentModelFailure(
                    classified.code, false, classified.message.orEmpty(),
                    localRuntime = classified.localRuntime,
                )
                if (!classified.retryable || !purpose.allowsAutomaticRetry) throw classified
                val retryAfterMs = classified.retryAfterMs
                if (retryAfterMs != null && retryAfterMs > MAX_RETRY_AFTER_MS) {
                    throw AgentModelFailure(classified.code, false, "模型服务商要求等待更久，本次停止自动重试。请稍后重试。")
                }
                val maxRetries = maxRetriesFor(classified)
                if (retries >= maxRetries) {
                    throw AgentModelFailure(
                        classified.code, false,
                        "${classified.message} 已重试 $retries 次仍未恢复，已保留此前完成的工具结果。",
                        classified,
                        classified.localRuntime,
                    )
                }
                reserveRetry()
                retries += 1
                val adaptiveRetry = classified.code == AnthropicAdaptiveRetry.FAILURE_CODE
                if (adaptiveRetry) adaptiveThinking = true
                replayedEmpty = classified.code == "MODEL_EMPTY_RESPONSE"
                val delayMs = if (adaptiveRetry) 0L else
                    maxOf(BASE_DELAY_MS shl (retries - 1), retryAfterMs ?: 0L)
                onRetryScheduled(ScheduledRetry(round, retries, maxRetries, delayMs, classified.code))
                if (delayMs > 0) waitBeforeRetry(delayMs)
                throwIfCancelled()
                // 展示保留失败尝试，模型上下文与最终思考摘要只接纳成功尝试。
                discardAttemptReasoning()
                round += 1
            }
        }
    }

    @PublishedApi internal const val DEFAULT_MAX_RETRIES = 3
    @PublishedApi internal const val BASE_DELAY_MS = 2_000L
    @PublishedApi internal const val MAX_RETRY_AFTER_MS = 60_000L

    @Volatile
    var configuredDefaultMaxRetries: Int = DEFAULT_MAX_RETRIES

    @PublishedApi
    internal fun maxRetriesFor(failure: AgentModelFailure): Int {
        val configured = configuredDefaultMaxRetries.coerceIn(0, 10)
        if (configured == 0) return 0
        return when (failure.code) {
            // The provider first retries these as a non-stream request. If that also fails,
            // another multi-minute sequence only makes chat feel hung.
            "MODEL_TIMEOUT", "HTTP_408", "STREAM_INCOMPLETE" -> minOf(1, configured)
            "MODEL_CONNECTION_FAILED" -> minOf(2, configured)
            AnthropicAdaptiveRetry.FAILURE_CODE, "MODEL_EMPTY_RESPONSE" -> minOf(1, configured)
            else -> configured
        }
    }
}
