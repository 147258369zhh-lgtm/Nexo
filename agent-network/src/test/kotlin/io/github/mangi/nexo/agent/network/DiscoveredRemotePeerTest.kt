package io.github.mangi.nexo.agent.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class DiscoveredRemotePeerTest {
    @Test fun peerDiscoveryStartsEnabledTailnetWithoutConfiguredEndpoint() {
        assertTrue(shouldStartTailscaleDiscovery(true, true, true, false))
        assertFalse(shouldStartTailscaleDiscovery(false, true, true, false))
        assertFalse(shouldStartTailscaleDiscovery(true, false, true, false))
        assertFalse(shouldStartTailscaleDiscovery(true, true, false, false))
    }
    @Test fun tailnetOnlyIncludesOnlineNodesWithoutInventingPorts() {
        val peers = discoveredTailscalePeers(listOf(
            TailscalePeer("online", "100.64.0.1", true),
            TailscalePeer("offline", "100.64.0.2", false),
            TailscalePeer("missing", "", true),
        ))
        assertEquals(listOf(DiscoveredRemotePeer("online", "100.64.0.1", null, null, RemoteEndpointEvidence.TAILSCALE_PEER)), peers)
    }

    @Test fun lanRequiresPrivateHostAndAdvertisedPort() {
        assertEquals(DiscoveredRemotePeer("service", "192.168.1.2", 8443, "https", RemoteEndpointEvidence.LAN_SERVICE),
            discoveredLanPeer("service", "_https._tcp.", "192.168.1.2", 8443))
        assertNull(discoveredLanPeer("service", "_http._tcp.", "8.8.8.8", 80))
        assertNull(discoveredLanPeer("service", "_http._tcp.", "192.168.1.2", 0))
    }
}
