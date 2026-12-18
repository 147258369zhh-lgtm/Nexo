package io.github.mangi.nexo.agent.plugin2

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentPlugin2ModuleTest {
    @Test
    fun invocationDeniedAndShowcaseIdsExposeExpectedContracts() {
        val denied = Plugin2InvocationDenied("blocked", "PLUGIN2_DENIED")
        assertEquals("PLUGIN2_DENIED", denied.code)
        assertEquals("nexo.field_inspection", MiniAppShowcaseCatalog.ID_FIELD_INSPECTION)
    }
}
