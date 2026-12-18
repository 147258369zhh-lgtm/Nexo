package io.github.zhh_lgtm.nexo.metrics

import java.util.UUID

/** Single attempts from titles, archive classification, probes and local benchmarks. */
fun utilityMetricsSnapshot(
    operation: String,
    providerId: String,
    modelId: String,
    modelName: String,
    conversationId: String,
    requestUsage: AgentRequestUsage,
    complete: Boolean,
    durationMs: Long,
    completedAt: Long,
    succeeded: Boolean,
    resolvedPrice: AgentTokenPrice?,
    localRuntime: LocalRuntimeMetrics?,
): AgentRunTelemetrySnapshot {
    val safeDuration = durationMs.coerceAtLeast(1L)
    val startedAt = (completedAt - safeDuration).coerceAtLeast(1L)
    val runMetrics = AgentRunMetrics(
        rounds = 1,
        inputTokens = requestUsage.inputTokens,
        outputTokens = requestUsage.outputTokens,
        reasoningTokens = requestUsage.reasoningTokens,
        cachedTokens = requestUsage.cachedTokens,
        contextTokens = requestUsage.contextTokens,
        inputReportedRounds = if (requestUsage.inputTokens != null) 1 else 0,
        outputReportedRounds = if (requestUsage.outputTokens != null) 1 else 0,
        requestAttempts = 1,
        uncachedInputTokens = requestUsage.uncachedInputTokens,
        cacheReadTokens = requestUsage.cacheReadTokens,
        cacheWriteTokens = requestUsage.cacheWriteTokens,
        billableOutputTokens = requestUsage.billableOutputTokens,
        billingReportedRounds = if (complete) 1 else 0,
    )
    val runId = "util:${operation.take(24)}:${UUID.randomUUID()}"
    val status = if (succeeded) AgentMetricStatus.SUCCEEDED else AgentMetricStatus.FAILED
    val displayName = modelName.ifBlank { modelId }
    return AgentRunTelemetrySnapshot(
        runId = runId,
        source = "utility",
        operation = operation.take(48).ifBlank { "utility" },
        conversationId = conversationId,
        roomId = "",
        taskId = "",
        startedAt = startedAt,
        updatedAt = completedAt,
        completedAt = completedAt,
        durationMs = safeDuration,
        status = status,
        revision = 1L,
        metrics = runMetrics,
        models = listOf(
            AgentMetricModel(
                index = 0,
                providerId = providerId,
                modelId = modelId,
                name = displayName,
                metrics = runMetrics,
                price = resolvedPrice,
                priceCaptured = resolvedPrice != null,
            ),
        ),
        trace = emptyList(),
        omittedTraceSteps = 0L,
        requests = listOf(
            AgentMetricRequest(
                requestId = "$runId:req0",
                scopeId = "",
                order = 0L,
                providerId = providerId,
                modelId = modelId,
                name = displayName,
                round = 1,
                attempt = 1,
                startedAt = startedAt,
                startedElapsedMs = 0L,
                completedAt = completedAt,
                completedElapsedMs = safeDuration,
                status = status,
                httpCode = if (succeeded) 200 else null,
                failureCode = if (succeeded) "" else "utility_failed",
                responseMs = safeDuration,
                firstTextMs = localRuntime?.firstTokenMs,
                totalMs = safeDuration,
                usage = requestUsage,
                price = resolvedPrice,
                priceCaptured = resolvedPrice != null,
                localRuntime = localRuntime,
            ),
        ),
    )
}
