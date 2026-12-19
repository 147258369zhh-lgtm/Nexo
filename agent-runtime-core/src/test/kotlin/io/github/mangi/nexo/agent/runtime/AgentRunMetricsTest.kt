package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.data.model.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunMetricsTest {
    @Test
    fun upstreamRouteLabelsFormatFriendlyProviderAndAccountNames() {
        val model = Model(
            id = "m1",
            modelId = "workbuddy/glm-5.3",
            displayName = "GLM-5.3",
            ownedBy = "workbuddy",
            upstreamProviderName = "WorkBuddy",
            upstreamAccountCount = 2,
        )
        assertEquals("workbuddy", model.effectiveUpstreamProviderId)
        assertEquals("WorkBuddy", model.upstreamDisplayLabel())
        assertEquals("TRAE CN", Model.formatUpstreamProviderName("trae-cn"))
        assertEquals("Qoder 国内", Model.formatUpstreamProviderName("qoder-cn"))

        val ev = AgentEvent.ProviderResponseStarted(
            round = 1,
            httpCode = 200,
            upstreamProvider = "workbuddy",
            upstreamAccount = "主号",
            routeFallback = "true",
        )
        assertEquals("WorkBuddy 国内(主号)·容灾", ev.formatUpstreamRouteLabel())
        assertEquals("WorkBuddy 国际", Model.formatUpstreamProviderName("workbuddy-ai"))
    }

    @Test
    fun aggregatesToolAndTokenUsage() {
        val collector = AgentRunMetricsCollector()
        listOf<AgentEvent>(
            AgentEvent.RoundStarted(2, 1),
            AgentEvent.ToolStarted(2, "1", "observe_screen", ""),
            AgentEvent.ToolFinished(2, "1", "observe_screen", "", 0, 0, success = true),
            AgentEvent.UsageReceived(2, AgentTokenUsage(contextTokens = 100, inputTokens = 20, outputTokens = 30, reasoningTokens = 0, cachedTokens = 0)),
        ).forEach(collector::accept)
        val metrics = collector.snapshot()
        assertEquals(1, metrics.rounds)
        assertEquals(1, metrics.toolCalls)
        assertEquals(20L, metrics.inputTokens)
        assertEquals(1f, requireNotNull(metrics.successRate()), 0.001f)
        assertTrue(metrics.usageComplete)
    }

    @Test fun cumulativeAndDuplicateReportsReplaceTheirRoundAndPreserveAbsentFields() {
        val collector = AgentRunMetricsCollector()
        collector.accept(AgentEvent.RoundStarted(1, 1))
        collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 20, outputTokens = 4)))
        repeat(3) { collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(outputTokens = 10))) }
        collector.accept(AgentEvent.RoundStarted(2, 2))
        collector.accept(AgentEvent.UsageReceived(2, AgentTokenUsage(inputTokens = 8, outputTokens = 0)))
        assertEquals(28L, collector.snapshot().inputTokens)
        assertEquals(10L, collector.snapshot().outputTokens)
        assertEquals(2, collector.snapshot().rounds)
        assertTrue(collector.snapshot().usageComplete)
    }

    @Test fun missingUsageIsNotZeroAndIncompleteCoverageIsVisible() {
        val collector = AgentRunMetricsCollector()
        collector.accept(AgentEvent.RoundStarted(1, 1))
        assertNull(collector.snapshot().inputTokens)
        assertNull(collector.snapshot().successRate())
        collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 0, outputTokens = -1)))
        collector.accept(AgentEvent.RoundStarted(2, 2))
        assertEquals(0L, collector.snapshot().inputTokens)
        assertNull(collector.snapshot().outputTokens)
        assertEquals(1, collector.snapshot().inputReportedRounds)
        assertEquals(0, collector.snapshot().outputReportedRounds)
        assertFalse(collector.snapshot().usageComplete)
    }

    @Test fun toolOutcomeKeepsKnownResultsAndSeparatesRoundAndHostedIdentity() {
        val collector = AgentRunMetricsCollector()
        collector.accept(AgentEvent.ToolFinished(1, "same", "test", "", 0, 0, true))
        collector.accept(AgentEvent.ToolStarted(1, "same", "test", ""))
        collector.accept(AgentEvent.ToolFinished(1, "same", "test", "", 0, 0, null))
        collector.accept(AgentEvent.HostedToolFinished(1, "same", "search", false))
        collector.accept(AgentEvent.ToolStarted(2, "same", "test", ""))
        val metrics = collector.snapshot()
        assertEquals(3, metrics.toolCalls)
        assertEquals(1, metrics.succeededTools)
        assertEquals(1, metrics.failedTools)
        assertEquals(1, metrics.unresolvedTools)
        assertEquals(0.5f, requireNotNull(metrics.successRate()), 0.001f)
    }

    @Test fun modelBreakdownReconcilesRequestsRetriesImagesAndUsageWithoutReassigningOldRounds() {
        val collector = AgentRunMetricsCollector()
        collector.accept(AgentEvent.RunStarted(1, 200, 0, false))
        collector.accept(AgentEvent.RoundStarted(1, 1))
        repeat(2) { collector.accept(AgentEvent.ProviderRequestStarted(1)) }
        collector.accept(AgentEvent.ModelRetryScheduled(1, 1, 2, 1000, "timeout"))
        collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(contextTokens = 50, inputTokens = 20, outputTokens = 10)))
        collector.accept(AgentEvent.ToolFinished(1, "tool", "test", "", 0, 0, true))
        collector.accept(AgentEvent.ToolImagesAttached(1, "test", 1, 30))
        collector.modelAttempt(1)
        collector.accept(AgentEvent.RoundStarted(1, 1)) // duplicate late event cannot move old usage
        collector.accept(AgentEvent.RunStarted(1, 200, 0, false))
        collector.accept(AgentEvent.RoundStarted(2, 1))
        collector.accept(AgentEvent.ProviderRequestStarted(2))
        collector.accept(AgentEvent.UsageReceived(2, AgentTokenUsage(contextTokens = 5, inputTokens = 2, outputTokens = 1)))
        repeat(2) { collector.accept(AgentEvent.ContextCompaction("compact1", "completed")) }
        val first = collector.snapshot(0)
        val second = collector.snapshot(1)
        assertEquals(20L, first.inputTokens)
        assertEquals(50, first.contextTokens)
        assertEquals(1, first.succeededTools)
        assertEquals(230L, first.imageBytes)
        assertEquals(2, first.requestAttempts)
        assertEquals(1, first.retries)
        assertEquals(2L, second.inputTokens)
        assertEquals(5, second.contextTokens)
        assertEquals(1, second.completedCompactions)
        assertEquals(collector.snapshot().imageBytes, first.imageBytes + second.imageBytes)
        assertEquals(collector.snapshot().requestAttempts, first.requestAttempts + second.requestAttempts)
    }

    @Test fun approvalRemainsWithRequestingModelWhenTheAnswerArrivesAfterFallback() {
        val collector = AgentRunMetricsCollector()
        fun phase(id: String, state: RunApprovalPhase) =
            collector.accept(AgentEvent.ApprovalChanged(id, "terminal", state))
        phase("first", RunApprovalPhase.REQUESTED)
        collector.modelAttempt(1)
        phase("first", RunApprovalPhase.APPROVED)
        phase("first", RunApprovalPhase.REQUESTED)
        phase("second", RunApprovalPhase.REJECTED)
        assertEquals(1, collector.snapshot(0).approvalsApproved)
        assertEquals(1, collector.snapshot(0).approvalRequests)
        assertEquals(1, collector.snapshot(1).approvalsRejected)
        assertEquals(1, collector.snapshot(1).approvalRequests)
        assertEquals(2, collector.snapshot().approvalRequests)
    }

    @Test fun approvalLifecycleIsCountedOnceByLatestDurablePhase() {
        val collector = AgentRunMetricsCollector()
        collector.accept(AgentEvent.ApprovalChanged("a1", "terminal", RunApprovalPhase.REQUESTED))
        collector.accept(AgentEvent.ApprovalChanged("a1", "terminal", RunApprovalPhase.REQUESTED))
        collector.accept(AgentEvent.ApprovalChanged("a1", "terminal", RunApprovalPhase.APPROVED))
        collector.accept(AgentEvent.ApprovalChanged("a2", "app_state_control", RunApprovalPhase.REQUESTED))
        collector.accept(AgentEvent.ApprovalChanged("a2", "app_state_control", RunApprovalPhase.REJECTED))
        collector.accept(AgentEvent.ApprovalChanged("a3", "request_user_input", RunApprovalPhase.REQUESTED))
        collector.accept(AgentEvent.ApprovalChanged("a3", "request_user_input", RunApprovalPhase.TIMED_OUT))
        collector.accept(AgentEvent.ApprovalChanged("a4", "terminal", RunApprovalPhase.REQUESTED))
        collector.accept(AgentEvent.ApprovalChanged("a4", "terminal", RunApprovalPhase.CANCELLED))
        collector.accept(AgentEvent.ApprovalChanged("a5", "terminal", RunApprovalPhase.REQUESTED))
        collector.accept(AgentEvent.ApprovalChanged("a5", "terminal", RunApprovalPhase.FAILED))

        val metrics = collector.snapshot()
        assertEquals(5, metrics.approvalRequests)
        assertEquals(1, metrics.approvalsApproved)
        assertEquals(1, metrics.approvalsRejected)
        assertEquals(1, metrics.approvalsTimedOut)
        assertEquals(1, metrics.approvalsCancelled)
        assertEquals(1, metrics.approvalsFailed)
    }
}
