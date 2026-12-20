package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentBillingTokens
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.RunModelBudgetPort
import io.github.mangi.nexo.agent.runtime.RunModelBudgetTicket
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetRecord
import io.github.zhh_lgtm.nexo.application.api.ModelBudgetRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ModelRequestAccountingTest {
    private val request = ProviderRequest(
        ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "fixture", systemPrompt = ""),
        JSONArray(), JSONArray(), budgetOutputTokenCeiling = 30,
    )

    private class Budget(private val failSettle: Boolean = false) : RunModelBudgetPort {
        var count = 0
        val settled = mutableListOf<Pair<AgentTokenUsage?, Boolean>>()
        override fun reserve(request: ProviderRequest, embeddedLocal: Boolean): RunModelBudgetTicket {
            val id = RunId("fixture")
            count++
            val entry = ModelBudgetRequest("attempt-$count", id, "provider", "model", "CHAT")
            val record = ModelBudgetRecord(entry, id, count.toLong(), null, null)
            return RunModelBudgetTicket(record, null, embeddedLocal, 10)
        }

        override fun settle(ticket: RunModelBudgetTicket, usage: AgentTokenUsage?, successful: Boolean) {
            settled += usage to successful
            if (failSettle) error("storage failure")
        }
    }

    @Test fun settleFailureDuringCompatibilityRetryNeverDebitsTheTicketTwice() {
        val budget = Budget(failSettle = true)
        assertThrows(IllegalStateException::class.java) {
            accountModelRequest(request, budget, false, {}) { _, emit ->
                emit(ProviderEvent.RequestStarted)
                emit(ProviderEvent.RequestStarted)
                error("must stop")
            }
        }
        assertEquals(1, budget.count)
        assertEquals(listOf(null to false), budget.settled)
    }

    @Test fun suspendRequestPreservesSparseUsageAndDoesNotMixRetriedAttempts() = runBlocking {
        val budget = Budget()
        accountModelRequest(request, budget, false, {}) { bounded, emit ->
            assertEquals(10, bounded.budgetOutputTokenCeiling)
            emit(ProviderEvent.RequestStarted)
            emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 5, upstreamCost = 0.2, upstreamCurrency = "CNY")))
            yield()
            emit(ProviderEvent.Usage(AgentTokenUsage(outputTokens = 2)))
            emit(ProviderEvent.RequestStarted)
            emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = -1, outputTokens = 4)))
            ProviderResponse(JSONObject().put("content", "ok").put("finish_reason", "stop"))
        }
        assertEquals(2, budget.count)
        assertEquals(listOf(false, true), budget.settled.map { it.second })
        val first = requireNotNull(budget.settled[0].first)
        assertEquals(5, first.inputTokens)
        assertEquals(2, first.outputTokens)
        assertEquals("CNY", first.upstreamCurrency)
        val last = requireNotNull(budget.settled[1].first)
        assertEquals(AgentBillingTokens.INVALID, last.billingBasis)
        assertNull(last.inputTokens)
        assertNull(last.upstreamCost)
    }

    @Test fun missingBudgetLeavesTransportUntouched() {
        var called = false
        accountModelRequest(request, null, false, {}) { original, _ ->
            called = true
            assertSame(request, original)
            ProviderResponse(JSONObject().put("content", "ok"))
        }
        assertTrue(called)
    }

    @Test fun cancellationSettlesAsUnsuccessfulWithoutInventingUsage() {
        val budget = Budget()
        val cancellation = CancellationException("stop")
        assertThrows(CancellationException::class.java) {
            accountModelRequest(request, budget, false, {}) { _, emit ->
                emit(ProviderEvent.RequestStarted)
                throw cancellation
            }
        }
        assertEquals(1, budget.settled.size)
        assertNull(budget.settled.single().first)
        assertFalse(budget.settled.single().second)
    }
    @Test fun missingCountersAreEstimatedWithoutCertifyingACostOrReplacingUpstreamFields() {
        val events = mutableListOf<ProviderEvent>()
        accountModelRequest(request, null, false, events::add) { _, emit ->
            emit(ProviderEvent.RequestStarted)
            emit(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 41)))
            ProviderResponse(JSONObject().put("content", "你好"))
        }
        val receipt = (events.last() as ProviderEvent.Usage).usage
        assertEquals(41, receipt.inputTokens)
        assertTrue(requireNotNull(receipt.outputTokens) > 0)
        assertNull(receipt.upstreamCost)
        assertEquals(AgentBillingTokens.UNKNOWN, receipt.billingBasis)
    }
}
