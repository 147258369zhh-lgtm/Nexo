package io.github.mangi.nexo.agent.gateway

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoGatewayNetworkTest {
    @Test fun hostHeaderIsBoundToTheSelectedAccessScopeAndPort() {
        assertTrue(NexoGatewayNetwork.allowedHost("127.0.0.1:3425", 3425, allowLan = false, lanAddresses = emptySet()))
        assertTrue(NexoGatewayNetwork.allowedHost("localhost:3425", 3425, allowLan = false, lanAddresses = emptySet()))
        assertFalse(NexoGatewayNetwork.allowedHost("192.168.1.20:3425", 3425, allowLan = false, lanAddresses = setOf("192.168.1.20")))
        assertTrue(NexoGatewayNetwork.allowedHost("192.168.1.20:3425", 3425, allowLan = true, lanAddresses = setOf("192.168.1.20")))
        assertFalse(NexoGatewayNetwork.allowedHost("gateway.local:3425", 3425, allowLan = true, lanAddresses = setOf("192.168.1.20")))
        assertFalse(NexoGatewayNetwork.allowedHost("192.168.1.20:80", 3425, allowLan = true, lanAddresses = setOf("192.168.1.20")))
        assertFalse(NexoGatewayNetwork.allowedHost("192.168.1.20", 3425, allowLan = true, lanAddresses = setOf("192.168.1.20")))
    }
}
