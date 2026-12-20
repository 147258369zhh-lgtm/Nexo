package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentMetricStatus
import io.github.zhh_lgtm.nexo.metrics.AgentRunTelemetrySnapshot
import io.github.mangi.nexo.agent.model.ModelConfig
import org.junit.Assert.*
import org.junit.Test

class AgentRunTelemetryTest {
    @Test fun repeatedPhysicalRequestsNeverInheritPreviousCumulativeUsage() {
        val collector = AgentRunMetricsCollector()
        collector.accept(AgentEvent.RoundStarted(1, 1))
        collector.accept(AgentEvent.ProviderRequestStarted(1))
        collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 8, outputTokens = 4)))
        collector.accept(AgentEvent.ProviderRequestStarted(1))
        collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 2, outputTokens = 1)))
        assertEquals(10L, collector.snapshot().inputTokens)
        assertEquals(5L, collector.snapshot().outputTokens)
        collector.accept(AgentEvent.ProviderRequestStarted(1))
        collector.accept(AgentEvent.UsageReceived(1, AgentTokenUsage(outputTokens = 3)))
        assertEquals(10L, collector.snapshot().inputTokens)
        assertEquals(8L, collector.snapshot().outputTokens)
    }
    @Test fun actualRequestOwnsRoundAcrossLongPoolsAndReturningToPrimary() {
        val request = request()
        val telemetry = AgentRunTelemetry(request)
        for (round in 1..10) {
            telemetry.accept(AgentEvent.RoundStarted(round, 1))
            telemetry.modelAttempt(if (round == 10) request.config else request.config.copy(model = "backup-$round"))
            telemetry.accept(AgentEvent.ProviderRequestStarted(round))
            telemetry.accept(AgentEvent.UsageReceived(round, AgentTokenUsage(inputTokens = round)))
        }
        val snapshot = telemetry.finish(true)
        assertEquals(10, snapshot.models.size)
        assertEquals(55L, snapshot.metrics.inputTokens)
        assertEquals(10L, snapshot.models.single { it.modelId == "main" }.metrics.inputTokens)
        assertEquals(9L, snapshot.models.single { it.modelId == "backup-9" }.metrics.inputTokens)
    }

    private fun request(source: String = "runtime", payload: String = "") = AgentRuntimeWire.RunRequest(
        runId = "metric-run", prompt = "PRIVATE_PROMPT", images = emptyList(),
        config = ModelConfig(baseUrl = "https://private.invalid", apiKey = "PRIVATE_KEY", model = "main", providerId = "provider", systemPrompt = "PRIVATE_SYSTEM_PROMPT"),
        handoff = AgentRuntimeWire.EntryHandoff("entry", source, payload),
    )

    @Test fun replayAndCancellationDoNotRecountOrChangeTheTerminalSnapshot() {
        var clock = 100L
        val snapshots = mutableListOf<AgentRunTelemetrySnapshot>()
        val telemetry = AgentRunTelemetry(request(), wallClock = { 1000 + clock }, monotonicClock = { clock }, onSnapshot = snapshots::add)
        val session = AgentRuntimeSession("metric-run", AgentRunController(), telemetry = telemetry)
        session.emit(AgentEvent.RoundStarted(1, 1))
        session.emit(AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 8, outputTokens = 2)))
        repeat(3) { assertTrue(session.attach({}, {})) }
        assertEquals(8L, telemetry.snapshot().metrics.inputTokens)
        clock = 600L
        assertTrue(session.cancel("PRIVATE_ERROR"))
        val terminal = telemetry.snapshot()
        assertEquals(AgentMetricStatus.CANCELLED, terminal.status)
        assertEquals(500L, terminal.durationMs)
        clock = 9900L
        assertFalse(session.emit(AgentEvent.UsageReceived(1, AgentTokenUsage(inputTokens = 999))))
        assertFalse(session.complete(AgentRuntimeWire.RunResult("metric-run", true, "done")))
        assertEquals(terminal, telemetry.finish(true))
        assertEquals(1, snapshots.count { it.status == AgentMetricStatus.CANCELLED })
    }

    @Test fun diagnosticCallbackFailureCannotFailARealRun() {
        val telemetry = AgentRunTelemetry(request(), onSnapshot = { error("diagnostic failure") })
        val session = AgentRuntimeSession("metric-run", AgentRunController(), telemetry = telemetry)
        assertTrue(session.emit(AgentEvent.RoundStarted(1, 1)))
        assertTrue(session.complete(AgentRuntimeWire.RunResult("metric-run", true, "answer")))
        assertEquals(AgentMetricStatus.SUCCEEDED, telemetry.snapshot().status)
    }
}
