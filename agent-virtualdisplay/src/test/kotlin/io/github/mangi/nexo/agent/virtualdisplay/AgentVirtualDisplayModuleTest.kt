package io.github.mangi.nexo.agent.virtualdisplay

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentVirtualDisplayModuleTest {
    @Test
    fun virtualDisplayTaskMovePrefersFocusedMatchingPackage() {
        val tasks = listOf(
            VirtualDisplayTaskMove.Task(id = 1, displayId = 2, packageName = "com.example.a", visible = true, focused = false),
            VirtualDisplayTaskMove.Task(id = 2, displayId = 2, packageName = "com.example.a", visible = true, focused = true),
        )
        assertEquals(2, VirtualDisplayTaskMove.find(tasks, displayId = 2, packageName = "com.example.a")?.id)
    }
}
