package io.github.mangi.nexo.fork.a2a

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class A2APeerIdentityTest {
    @Test fun tokenFingerprintIsCompatibleWithExistingGrants() {
        assertEquals("token-fee3cc2a62e7", a2aTokenPeerId("a2a-member"))
    }

    @Test fun rejectsPairingWithEmbeddedCredentials() {
        val peer = A2APairedTunnelPeer("node", "100.70.12.2", "peer-access")
        assertThrows(A2AProtocolException::class.java) {
            A2ATrustedPeerPolicy.forEndpoint("https://user@100.70.12.2/a2a", peer, "node")
        }
    }
}
