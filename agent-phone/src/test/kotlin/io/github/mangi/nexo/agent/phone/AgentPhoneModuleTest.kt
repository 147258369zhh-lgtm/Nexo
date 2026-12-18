package io.github.mangi.nexo.agent.phone

import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPhoneModuleTest {
    @Test
    fun phoneOperationCatalogExposesReadsAndWrites() {
        assertTrue("list_alarms" in PhoneOperationCatalog.tools)
        assertTrue("set_alarm" in PhoneOperationCatalog.writes)
    }
}
