package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTasksModuleTest {
    @Test
    fun automationAppOptionHoldsPackageAndLabel() {
        val option = AutomationAppOption(packageName = "io.github.zhh_lgtm.nexo", label = "Nexo")
        assertEquals("io.github.zhh_lgtm.nexo", option.packageName)
        assertEquals("Nexo", option.label)
    }
}
