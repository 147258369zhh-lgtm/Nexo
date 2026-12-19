package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AutomationPluginActionTest {
    @Test fun absentAndConfiguredActionsStayDistinct() {
        assertNull(AutomationPluginAction.parse("{}"))
        val step = requireNotNull(AutomationPluginAction.parse("""{"pluginAction":{"pluginId":"p","tool":"sync"}}"""))
        assertEquals("p", step.pluginId)
        assertEquals("sync", step.cliAction)
        assertEquals("{}", step.actionArgsJson)
    }

    @Test fun malformedActionCannotFallBackToModelOrEmptyArgs() {
        for (action in listOf("null", "1", "{}", """{"pluginId":"p","handler":false}""",
            """{"pluginId":"p","handler":"send","args":"bad"}""")) {
            assertThrows(IllegalArgumentException::class.java) {
                AutomationPluginAction.parse("""{"pluginAction":$action}""")
            }
        }
        assertThrows(IllegalArgumentException::class.java) { AutomationPluginAction.parse("{}{}") }
    }
}
