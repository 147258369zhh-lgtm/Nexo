package io.github.mangi.nexo.agent.cli

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCliModuleTest {
    @Test
    fun cliBridgeRegistryStartsEmpty() {
        val registry = NexoCliBridgeRegistryImpl()
        assertTrue(registry.listCommands().isEmpty())
        assertNull(registry.resolve("unknown"))
    }
}
