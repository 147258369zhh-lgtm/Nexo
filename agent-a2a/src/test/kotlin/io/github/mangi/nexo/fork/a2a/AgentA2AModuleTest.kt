package io.github.mangi.nexo.fork.a2a

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentA2AModuleTest {
    @Test
    fun replayCacheRejectsDuplicateNonceAndStaleTimestamp() {
        val now = 1_700_000_000L
        val cache = ImReplayNonceCache(clockSeconds = { now })
        assertEquals(ImReplayCheckResult.Accepted, cache.checkAndRecord(ImGatewayChannel.WEBHOOK, now, "nonce-1234"))
        assertTrue(cache.checkAndRecord(ImGatewayChannel.WEBHOOK, now, "nonce-1234") is ImReplayCheckResult.Rejected)
        assertTrue(cache.checkAndRecord(ImGatewayChannel.WEBHOOK, now - 600, "nonce-5678") is ImReplayCheckResult.Rejected)
    }

    @Test
    fun pairingCodeRoundTripsCleanly() {
        val raw = A2APairingCode.encode("Phone A", "https://peer.example.com/.well-known/agent.json", "tok-123")
        val decoded = A2APairingCode.decode(raw)
        assertEquals("Phone A", decoded.displayName)
        assertEquals("https://peer.example.com/.well-known/agent.json", decoded.agentCardUrl)
    }
}
