package io.github.mangi.nexo.agent.connector

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentConnectorModuleTest {
    @Test
    fun connectorDescriptorAndHealthWorkCleanly() {
        val cap = ConnectorCapability(id = "list", title = "List", description = "List items")
        val descriptor = ConnectorDescriptor(
            id = "demo",
            name = "Demo",
            kind = ConnectorKind.REST,
            transport = "https",
            capabilities = listOf(cap),
        )
        assertEquals("demo", descriptor.id)
        assertTrue(ConnectorHealth(available = true, detail = "ok").available)
    }
}
