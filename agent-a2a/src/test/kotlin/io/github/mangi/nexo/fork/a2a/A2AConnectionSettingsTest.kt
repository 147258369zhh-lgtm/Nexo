package io.github.mangi.nexo.fork.a2a

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A2AConnectionSettingsTest {
    @Test fun formAndTransportAgreeOnTheManualEndpointBoundary() {
        val cases = mapOf(
            "https://example.org/card" to true,
            "http://127.0.0.1:6170/card" to true,
            "http://192.168.1.1/card" to true,
            "http://8.8.8.8/card" to false,
            "ftp://127.0.0.1/card" to false,
            "not a URL" to false,
        )
        for ((url, expected) in cases) {
            assertEquals(url, expected, isManualPeerEndpointAllowed(url))
            assertEquals(url, expected, runCatching { a2aPeerPolicyForManualEndpoint(url) }.isSuccess)
        }
    }

    @Test fun defaultAndNamedCredentialsNeverAdoptStaleTiers() {
        val peer = A2APeerTokenRecord("id", "name", "named", 1, 1)
        val settings = A2AInboundSnapshot(false, 6170, null, null, "current", null, peerTokens = listOf(peer))
        val tiers = mapOf("named" to A2AToolTier.CUSTOM, "old" to A2AToolTier.RESTRICTED)
        val grants = settings.credentialGrants(tiers)
        assertEquals(mapOf(a2aTokenPeerId("current") to A2AToolTier.READ_ONLY), grants.currentCredentialTiers)
        assertEquals(1, grants.inactiveAuthorizationCount)
        assertTrue(settings.copy(token = "").credentialGrants(tiers).currentCredentialTiers.isEmpty())
        assertFalse(grants.currentCredentialTiers.containsKey("named"))
    }

    @Test fun labelsUseStrictDecodingAndLeaveBlankFallbackToEachDisplay() {
        fun peer(json: String?) = A2AInboundTaskEntity(
            "t", "m", "room", "question", "AUTH_REQUIRED", null, null, 1, 1, accessJson = json,
        ).approvalPeerId()
        assertNull(peer(null))
        assertNull(peer("{"))
        assertNull(peer("""{"peerId":"unexpected","tier":"read_only","allowedTools":[],"extra":true}"""))
        assertEquals("", peer("""{"peerId":"","tier":"read_only","allowedTools":[]}"""))
        assertEquals("named", peer("""{"peerId":"named","tier":"read_only","allowedTools":[]}"""))
    }
}
