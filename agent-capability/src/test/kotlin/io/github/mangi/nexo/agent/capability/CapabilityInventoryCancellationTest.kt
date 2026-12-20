package io.github.mangi.nexo.agent.capability

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CapabilityInventoryCancellationTest {
    @Test fun cancelledPluginProjectionStopsBeforeTheNextRecord() {
        var continued = false
        val registry = UnifiedCapabilityBusRegistry(
            hasSecret = { error("unexpected credential lookup") },
            secretRevision = { error("unexpected credential lookup") },
            mcpServersProvider = { emptyList() },
            apiConnectorsProvider = { emptyList() },
            savedConnectorsProvider = { emptyList() },
            pluginInventoryProvider = {
                listOf(
                    { throw CancellationException("plugin cancelled") },
                    { continued = true; error("unexpected second plugin") },
                )
            },
            mailRegistrations = { emptyList() },
            driveRegistrations = { emptyList() },
            apiToolName = { _, _ -> error("unexpected api") },
            apiCredentialAvailable = { error("unexpected api") },
            vaultMatches = { _, _ -> error("unexpected vault") },
        )
        assertEquals("plugin cancelled", assertThrows(CancellationException::class.java) {
            runBlocking { registry.registrationsSuspend() }
        }.message)
        assertFalse(continued)
    }

    @Test fun cancellationStopsBeforeConsultingOtherInventories() {
        val cancelled = CancellationException("stop")
        var continued = false
        val registry = UnifiedCapabilityBusRegistry(
            hasSecret = { error("unexpected credential lookup") },
            secretRevision = { error("unexpected credential lookup") },
            mcpServersProvider = { throw cancelled },
            apiConnectorsProvider = { continued = true; emptyList() },
            savedConnectorsProvider = { emptyList() },
            pluginInventoryProvider = { emptyList() },
            mailRegistrations = { emptyList() },
            driveRegistrations = { emptyList() },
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
