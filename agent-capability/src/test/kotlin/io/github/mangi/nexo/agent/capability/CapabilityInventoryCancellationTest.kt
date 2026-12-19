package io.github.mangi.nexo.agent.capability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CapabilityInventoryCancellationTest {
    @Test fun cancellationStopsBeforeConsultingOtherInventories() {
        val cancelled = CancellationException("stop")
        var continued = false
        val registry = UnifiedCapabilityBusRegistry(
            hasSecret = { error("unexpected credential lookup") },
            secretRevision = { error("unexpected credential lookup") },
            mcpServersProvider = { throw cancelled },
            apiConnectorsProvider = { continued = true; emptyList() },
            savedConnectorsProvider = { emptyList() },
            pluginInventoryProvider = { emptyList<io.github.mangi.nexo.agent.plugin2.Plugin2Record>() to false },
            mailRegistrations = { emptyList() },
            driveRegistrations = { emptyList() },
            pluginToolName = { _, _ -> error("unexpected plugin") },
            apiToolName = { _, _ -> error("unexpected api") },
            apiCredentialAvailable = { error("unexpected api") },
            vaultMatches = { _, _ -> error("unexpected vault") },
        )
        assertEquals(cancelled.message, assertThrows(CancellationException::class.java) {
            runBlocking { registry.registrationsSuspend() }
        }.message)
        assertFalse(continued)
    }
}
