package io.github.mangi.nexo.agent.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfiguredRemoteEndpointTest {
    @Test fun lanRequiresExactAddressAndPort() {
        val endpoints = configuredRemoteEndpoints(listOf("http://192.168.1.2:8080/path", "https://192.168.1.2"))
        assertEquals(setOf(RemoteEndpointCandidate(endpoints[0].url, RemoteEndpointEvidence.LAN_SERVICE)),
            matchLanEndpoints(endpoints, "192.168.1.2", 8080))
        assertTrue(matchLanEndpoints(endpoints, "192.168.1.3", 8080).isEmpty())
        assertTrue(matchLanEndpoints(endpoints, "192.168.1.2", 8081).isEmpty())
    }

    @Test fun peersOnlyProvideHostEvidence() {
        val endpoints = configuredRemoteEndpoints(listOf("http://100.64.0.1:8080", "https://host.example.ts.net"))
        val peers = listOf(TailscalePeer("host.example.ts.net", "100.64.0.1", true))
        assertEquals(2, matchTailscalePeers(endpoints, peers).size)
        assertTrue(matchTailscalePeers(endpoints, peers.map { it.copy(online = false) }).isEmpty())
    }

    @Test fun rejectsInvalidUrlsAndAppliesDefaultPorts() {
        val endpoints = configuredRemoteEndpoints(listOf("https://example.com", "http://example.com", "ftp://example.com", "http://user:pass@example.com"))
        assertEquals(listOf(443, 80), endpoints.map { it.port })
    }
}
