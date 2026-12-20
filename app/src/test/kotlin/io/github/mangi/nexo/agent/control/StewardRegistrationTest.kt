package io.github.mangi.nexo.agent.control

import org.junit.Assert.assertEquals
import org.junit.Test

class StewardRegistrationTest {
    @Test fun orderedRegistrationsRetainTheirAuthorizationLevels() {
        assertEquals("steward_suite", StewardControlProvider.providerId)
        assertEquals(
            listOf(
                "nexo.guide.search" to NexoControlDanger.SAFE,
                "nexo.guide.inspect_app" to NexoControlDanger.SAFE,
                "settings.provider.upsert_connection" to NexoControlDanger.CONFIRM,
                "settings.provider.fetch_models" to NexoControlDanger.WRITE,
                "settings.provider.probe_and_activate" to NexoControlDanger.CONFIRM,
                "settings.token_price.configure" to NexoControlDanger.WRITE,
            ),
            StewardControlProvider.capabilities().map { it.info.id to it.info.danger },
        )
    }
}
