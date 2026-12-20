package io.github.zhh_lgtm.nexo.metrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MetricRequestLedgerTest {
    @Test fun requestLifecycleCapturesBoundedTimingUsageAndGatewayLabel() {
        var clock = 0L
        val ledger = MetricRequestLedger("scope", { 1_000L + clock }, { clock })
        val price = AgentTokenPrice.create("USD", "1", "2", now = 10)
        assertTrue(ledger.start(1, "gateway", "model", "Model", price, true))
        clock = 120
        assertTrue(ledger.responseStarted(1, 200, "Provider(account)·容灾", gatewayProviderId = "gateway"))
        clock = 350
        assertTrue(ledger.firstText(1))
        clock = 400
        assertFalse(ledger.firstText(1))
        val localRuntime = LocalRuntimeMetrics(
            backend = LocalRuntimeBackend.GPU,
            modelFormat = "GGUF",
            modelId = "local-model",
            firstTokenMs = 120,
            promptTokens = 40,
            generatedTokens = 3,
            promptCacheHitTokens = 5,
        )
        assertTrue(ledger.usage(1, AgentRequestUsage(inputTokens = 40, outputTokens = 3), localRuntime))
        clock = 900
        assertTrue(ledger.assistantReceived(1))

        val request = ledger.snapshot().single()
        assertEquals("scope:0", request.requestId)
        assertEquals(0L, request.order)
        assertEquals("Model · Provider(account)·容灾", request.name)
        assertEquals(1, request.round)
        assertEquals(1, request.attempt)
        assertEquals(1_000L, request.startedAt)
        assertEquals(120L, request.responseMs)
        assertEquals(350L, request.firstTextMs)
        assertEquals(900L, request.totalMs)
        assertEquals(AgentMetricStatus.SUCCEEDED, request.status)
        assertEquals("USD", request.price?.currency)
        assertTrue(request.priceCaptured)
        assertEquals(AgentRequestUsage(inputTokens = 40, outputTokens = 3), request.usage)
        assertEquals(localRuntime, request.localRuntime)
    }

    @Test fun retryCreatesAttemptNumberAndFiltersUnsafeFailureCode() {
        var clock = 0L
        val ledger = MetricRequestLedger("", { 2_000L + clock }, { clock })
        assertTrue(ledger.start(1, "provider", "model", "Model", null, false))
        clock = 90
        assertTrue(ledger.retryScheduled(1, 1, "server_5xx"))
        clock = 2_000
        assertTrue(ledger.start(2, "provider", "model", "Model", null, false))
        assertEquals(2, ledger.snapshot().last().attempt)
        assertTrue(ledger.runFailed())

        val requests = ledger.snapshot()
        assertEquals(2, requests.size)
        assertEquals(AgentMetricStatus.FAILED, requests[0].status)
        assertEquals("server_5xx", requests[0].failureCode)
        assertEquals(90L, requests[0].totalMs)
        assertEquals(AgentMetricStatus.FAILED, requests[1].status)
        assertEquals("run_failed", requests[1].failureCode)

        val unsafe = MetricRequestLedger("unsafe", { 10L }, { 0L })
        unsafe.start(1, "provider", "model", "Model", null, false)
        unsafe.retryScheduled(1, 1, "private reason / token")
        assertEquals("", unsafe.snapshot().single().failureCode)
    }

    @Test fun finishClosesLatestRequestAsCancelledInterruptedOrFailed() {
        val cancelled = MetricRequestLedger("cancel", { 10L }, { 5L })
        cancelled.start(1, "p", "m", "Model", null, false)
        assertTrue(cancelled.finish(ok = false, cancelled = true))
        assertEquals(AgentMetricStatus.CANCELLED, cancelled.snapshot().single().status)
        assertEquals("run_cancelled", cancelled.snapshot().single().failureCode)

        val interrupted = MetricRequestLedger("interrupt", { 10L }, { 5L })
        interrupted.start(1, "p", "m", "Model", null, false)
        assertTrue(interrupted.finish(ok = true, cancelled = false))
        assertEquals(AgentMetricStatus.INTERRUPTED, interrupted.snapshot().single().status)
        assertEquals("run_interrupted", interrupted.snapshot().single().failureCode)

        val failed = MetricRequestLedger("failed", { 10L }, { 5L })
        failed.start(1, "p", "m", "Model", null, false)
        assertTrue(failed.finish(ok = false, cancelled = false))
        assertEquals(AgentMetricStatus.FAILED, failed.snapshot().single().status)
        assertEquals("run_failed", failed.snapshot().single().failureCode)
        assertEquals(10L, failed.snapshot().single().completedAt)
    }

    @Test fun finishClosesEveryOpenRequestAndRejectsLateUpdates() {
        var elapsed = 0L
        val ledger = MetricRequestLedger("scope", { 1_000L + elapsed }, { elapsed })
        ledger.start(1, "p", "m", "Model", null, false)
        elapsed = 10
        ledger.start(2, "p", "m", "Model", null, false)
        elapsed = 30
        assertTrue(ledger.finish(ok = false, cancelled = true))
        assertEquals(listOf(30L, 20L), ledger.snapshot().map { it.totalMs })
        assertTrue(ledger.snapshot().all { it.status == AgentMetricStatus.CANCELLED })
        assertFalse(ledger.firstText(1))
        assertFalse(ledger.finish(ok = false, cancelled = true))
    }

    @Test fun repeatedStartClosesPriorPhysicalRequestWithoutInventingSuccess() {
        var clock = 0L
        val ledger = MetricRequestLedger("scope", { 1_000L + clock }, { clock })
        ledger.start(1, "gateway", "model", "Model", null, false)
        ledger.responseStarted(1, 401, "account-a", "gateway")
        ledger.usage(1, AgentRequestUsage(inputTokens = 10), null)
        clock = 20
        ledger.start(1, "gateway", "model", "Model", null, false)
        assertEquals(AgentMetricStatus.FAILED, ledger.snapshot()[0].status)
        assertEquals(20L, ledger.snapshot()[0].totalMs)
        assertEquals(2, ledger.snapshot()[1].attempt)
        ledger.usage(1, AgentRequestUsage(inputTokens = 5, outputTokens = 2), null)
        ledger.assistantReceived(1)
        assertEquals(listOf(10L, 5L), ledger.snapshot().map { it.usage.inputTokens })
        assertEquals(AgentMetricStatus.SUCCEEDED, ledger.snapshot()[1].status)

        val interrupted = MetricRequestLedger("scope", { 0L }, { 0L })
        interrupted.start(1, "p", "m", "Model", null, false)
        interrupted.start(1, "p", "m", "Model", null, false)
        assertEquals(AgentMetricStatus.INTERRUPTED, interrupted.snapshot()[0].status)
        interrupted.finish(ok = false, cancelled = true)
        assertEquals(AgentMetricStatus.CANCELLED, interrupted.snapshot()[1].status)
    }

    @Test fun requestCountIsBoundedPerScope() {
        val ledger = MetricRequestLedger("scope", { 0L }, { 0L })
        repeat(MetricRequestLedger.MAX_REQUESTS_PER_SCOPE) {
            assertTrue(ledger.start(1, "p", "m", "Model", null, false))
        }
        assertFalse(ledger.start(1, "p", "m", "Model", null, false))
        assertEquals(MetricRequestLedger.MAX_REQUESTS_PER_SCOPE, ledger.snapshot().size)
    }
}
