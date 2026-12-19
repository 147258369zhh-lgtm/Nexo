package io.github.mangi.nexo.application.diagnostics

import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import org.junit.Assert.*
import org.junit.Test

class RequestAttemptLogTest {
    @Test fun successiveRequestsSplitUsageAndNeverEchoProviderStrings() {
        val rows = mutableListOf<String>()
        val log = RequestAttemptLog("private-id", "private-provider", "private-model", rows::add)
        log.event(ProviderEvent.RequestStarted)
        log.event(ProviderEvent.ResponseHeaders(429, "private-channel", "private-account", "private-model"))
        log.event(ProviderEvent.Usage(AgentTokenUsage(inputTokens = 9, upstreamCost = 0.7, upstreamCurrency = "USD")))
        log.event(ProviderEvent.RequestStarted)
        log.finish(AgentModelFailure("private-code", false, "private-message"))
        assertEquals(2, rows.size)
        assertTrue(rows.first().contains("HTTP=429 in=9 out=? reported=0.7 USD"))
        assertTrue(rows.last().contains("in=? out=? reported=? MODEL_ERROR"))
        assertFalse(rows.joinToString().contains("private"))
    }
}
