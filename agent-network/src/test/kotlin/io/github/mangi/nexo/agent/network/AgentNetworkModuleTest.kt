package io.github.mangi.nexo.agent.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentNetworkModuleTest {
    @Test
    fun tailscaleSettingsDefaultsAreSafe() {
        val settings = TailscaleSettings()
        assertFalse(settings.enabled)
        assertEquals(TailscaleSettings.DEFAULT_HOSTNAME, settings.hostname)
        assertTrue(settings.routeModels)
    }
}
