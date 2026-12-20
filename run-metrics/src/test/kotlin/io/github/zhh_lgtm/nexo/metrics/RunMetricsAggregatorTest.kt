package io.github.zhh_lgtm.nexo.metrics

import org.junit.Assert.assertEquals
import org.junit.Test

class RunMetricsAggregatorTest {
    @Test fun roundsKeepTheirOriginalModelAndSnapshotsAggregateCumulativeUsage() {
        val aggregator = RunMetricsAggregator()
        aggregator.accept(RunMetricsEvent.RunStarted(200))
        aggregator.accept(RunMetricsEvent.RoundStarted(1))
        aggregator.accept(RunMetricsEvent.RequestStarted(1))
        aggregator.accept(RunMetricsEvent.RequestStarted(1))
        aggregator.accept(RunMetricsEvent.UsageReceived(1, usage(
            input = 20, output = 10, uncached = 15, cacheRead = 5, cacheWrite = 0, billable = 10,
        )))
        aggregator.modelAttempt(1)
        aggregator.accept(RunMetricsEvent.RoundStarted(1))
        aggregator.accept(RunMetricsEvent.RunStarted(300))
        aggregator.accept(RunMetricsEvent.RoundStarted(2))
        aggregator.accept(RunMetricsEvent.UsageReceived(2, usage(
            input = 8, output = 2, uncached = 8, cacheRead = 0, cacheWrite = 0, billable = 2,
        )))

        val first = aggregator.snapshot(0)
        val second = aggregator.snapshot(1)
        assertEquals(1, first.rounds)
        assertEquals(20L, first.inputTokens)
        assertEquals(2, first.requestAttempts)
        assertEquals(200L, first.imageBytes)
        assertEquals(0, first.billingReportedRounds)
        assertEquals(1, second.rounds)
        assertEquals(8L, second.inputTokens)
        assertEquals(300L, second.imageBytes)
        assertEquals(2, aggregator.snapshot().rounds)
        assertEquals(28L, aggregator.snapshot().inputTokens)
    }

    @Test fun repeatedRequestsSumFinalCumulativeUsageAndKeepMissingAttemptsIncomplete() {
        val aggregator = RunMetricsAggregator()
        aggregator.accept(RunMetricsEvent.RequestStarted(1))
        aggregator.accept(RunMetricsEvent.UsageReceived(1, AgentRequestUsage(inputTokens = 10, outputTokens = 1)))
        aggregator.accept(RunMetricsEvent.UsageReceived(1, AgentRequestUsage(inputTokens = 10, outputTokens = 3)))
        aggregator.accept(RunMetricsEvent.RequestStarted(1))
        aggregator.accept(RunMetricsEvent.UsageReceived(1, AgentRequestUsage(inputTokens = 5, outputTokens = 2)))
        val complete = aggregator.snapshot()
        assertEquals(15L, complete.inputTokens)
        assertEquals(5L, complete.outputTokens)
        assertEquals(1, complete.inputReportedRounds)
        assertEquals(true, complete.usageComplete)
        aggregator.accept(RunMetricsEvent.RequestStarted(1))
        val incomplete = aggregator.snapshot()
        assertEquals(15L, incomplete.inputTokens)
        assertEquals(0, incomplete.inputReportedRounds)
        assertEquals(false, incomplete.usageComplete)
    }

    @Test fun toolOutcomesDeduplicateLocallyAndHostedCallsSeparately() {
        val aggregator = RunMetricsAggregator()
        aggregator.accept(RunMetricsEvent.ToolFinished(1, "same", false, true))
        aggregator.accept(RunMetricsEvent.ToolStarted(1, "same", false))
        aggregator.accept(RunMetricsEvent.ToolFinished(1, "same", false, null))
        aggregator.accept(RunMetricsEvent.ToolFinished(1, "same", true, false))
        aggregator.accept(RunMetricsEvent.ToolStarted(2, "same", false))
        aggregator.accept(RunMetricsEvent.ToolImagesAttached(2, -5))

        val metrics = aggregator.snapshot()
        assertEquals(3, metrics.toolCalls)
        assertEquals(1, metrics.succeededTools)
        assertEquals(1, metrics.failedTools)
        assertEquals(1, metrics.unresolvedTools)
        assertEquals(0L, metrics.imageBytes)
    }

    @Test fun retriesCompactionsAndApprovalLifecycleAreScopedToTheCurrentModel() {
        val aggregator = RunMetricsAggregator()
        aggregator.accept(RunMetricsEvent.RetryScheduled)
        aggregator.accept(RunMetricsEvent.CompactionCompleted("compact"))
        aggregator.accept(RunMetricsEvent.CompactionCompleted("compact"))
        aggregator.accept(RunMetricsEvent.ApprovalChanged("first", MetricApprovalPhase.REQUESTED))
        aggregator.modelAttempt(1)
        aggregator.accept(RunMetricsEvent.ApprovalChanged("first", MetricApprovalPhase.APPROVED))
        aggregator.accept(RunMetricsEvent.ApprovalChanged("first", MetricApprovalPhase.REQUESTED))
        aggregator.accept(RunMetricsEvent.ApprovalChanged("second", MetricApprovalPhase.REJECTED))

        val first = aggregator.snapshot(0)
        val second = aggregator.snapshot(1)
        assertEquals(1, first.retries)
        assertEquals(1, first.completedCompactions)
        assertEquals(1, first.approvalRequests)
        assertEquals(1, first.approvalsApproved)
        assertEquals(1, second.approvalRequests)
        assertEquals(1, second.approvalsRejected)
        assertEquals(2, aggregator.snapshot().approvalRequests)
    }

    private fun usage(
        input: Long,
        output: Long,
        uncached: Long,
        cacheRead: Long,
        cacheWrite: Long,
        billable: Long,
    ) = AgentRequestUsage(
        inputTokens = input,
        outputTokens = output,
        uncachedInputTokens = uncached,
        cacheReadTokens = cacheRead,
        cacheWriteTokens = cacheWrite,
        billableOutputTokens = billable,
    )
}
