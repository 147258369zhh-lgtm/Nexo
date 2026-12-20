package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class CloudCapabilityCacheTest {
    private fun config() = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true), CloudToolsCredentials())

    @Test
    fun replacingAnEqualProviderListInvalidatesBeforeExpiry() {
        var providers = mutableListOf<ProviderSetting>()
        val cache = CloudCapabilityCache({ 1L }, { providers }, ::config)
        val first = requireNotNull(cache.current(1L))
        assertSame(first, cache.current(2L))
        providers = mutableListOf()
        val second = requireNotNull(cache.current(3L))
        assertNotSame(first, second)
        assertSame(second, cache.current(3_000_000_002L))
        assertNotSame(second, requireNotNull(cache.current(3_000_000_003L)))
    }

    @Test
    fun generationChangeDuringLoadDoesNotPublishStaleCredentials() {
        var generation = 1L
        var loads = 0
        val cache = CloudCapabilityCache({ generation }, { null }) {
            if (++loads == 1) generation++
            config()
        }
        val first = requireNotNull(cache.current(1L))
        val second = requireNotNull(cache.current(2L))
        assertNotSame(first, second)
        assertSame(second, cache.current(3L))
        assertEquals(2, loads)
    }
}
