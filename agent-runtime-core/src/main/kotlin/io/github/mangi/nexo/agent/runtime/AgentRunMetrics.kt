package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.MetricApprovalPhase
import io.github.zhh_lgtm.nexo.metrics.RunMetricsAggregator
import io.github.zhh_lgtm.nexo.metrics.RunMetricsEvent

/** Adapts Runtime events and protocol usage onto the platform-independent metrics aggregator. */
class AgentRunMetricsCollector {
    private val aggregator = RunMetricsAggregator()

    fun modelAttempt(index: Int) = aggregator.modelAttempt(index)

    fun accept(event: AgentEvent) {
        val projected = when (event) {
            is AgentEvent.RunStarted -> RunMetricsEvent.RunStarted(event.initialImageBytes)
            is AgentEvent.RoundStarted -> RunMetricsEvent.RoundStarted(event.round)
            is AgentEvent.ProviderRequestStarted -> {
                cumulativeUsage.remove(event.round)
                RunMetricsEvent.RequestStarted(event.round)
            }
            is AgentEvent.ModelRetryScheduled -> RunMetricsEvent.RetryScheduled
            is AgentEvent.ContextCompaction -> if (event.phase == AgentEvent.ContextCompaction.PHASE_COMPLETED) {
                RunMetricsEvent.CompactionCompleted(event.operationId)
            } else {
                null
            }
            is AgentEvent.ApprovalChanged -> RunMetricsEvent.ApprovalChanged(
                event.approvalId,
                event.phase.toMetricPhase(),
            )
            is AgentEvent.UsageReceived -> {
                val merged = (cumulativeUsage[event.round] ?: AgentTokenUsage()).mergeCumulative(event.usage)
                cumulativeUsage[event.round] = merged
                RunMetricsEvent.UsageReceived(event.round, toMetricUsage(merged))
            }
            is AgentEvent.ToolStarted -> RunMetricsEvent.ToolStarted(event.round, event.toolCallId, hosted = false)
            is AgentEvent.HostedToolStarted -> RunMetricsEvent.ToolStarted(event.round, event.toolCallId, hosted = true)
            is AgentEvent.ToolFinished -> RunMetricsEvent.ToolFinished(
                event.round,
                event.toolCallId,
                hosted = false,
                success = event.success,
            )
            is AgentEvent.HostedToolFinished -> RunMetricsEvent.ToolFinished(
                event.round,
                event.toolCallId,
                hosted = true,
                success = event.success,
            )
            is AgentEvent.ToolImagesAttached -> RunMetricsEvent.ToolImagesAttached(event.round, event.imageBytes)
            else -> null
        }
        if (projected != null) aggregator.accept(projected)
    }

    fun snapshot(modelIndex: Int? = null): AgentRunMetrics = aggregator.snapshot(modelIndex)

    private val cumulativeUsage = mutableMapOf<Int, AgentTokenUsage>()

    private fun RunApprovalPhase.toMetricPhase() = when (this) {
        RunApprovalPhase.REQUESTED -> MetricApprovalPhase.REQUESTED
        RunApprovalPhase.APPROVED -> MetricApprovalPhase.APPROVED
        RunApprovalPhase.REJECTED -> MetricApprovalPhase.REJECTED
        RunApprovalPhase.TIMED_OUT -> MetricApprovalPhase.TIMED_OUT
        RunApprovalPhase.CANCELLED -> MetricApprovalPhase.CANCELLED
        RunApprovalPhase.FAILED -> MetricApprovalPhase.FAILED
    }
}
