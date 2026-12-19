package io.github.mangi.nexo.agent.virtualdisplay

import org.junit.Assert.*
import org.junit.Test

class VirtualDisplayTaskMoveTest {
    @Test fun matchingUsesExactSourceDisplayAndPackageAndNeverGuessesBlankPackage() {
        val task = VirtualDisplayTaskMove.Task(7, 4, "example.app")
        val before = listOf(task.copy(id = 8, displayId = 0), task.copy(id = 9, packageName = "other"), task)
        assertEquals(task, VirtualDisplayTaskMove.find(before, 4, "example.app"))
        assertNull(VirtualDisplayTaskMove.find(before, 4, ""))
        assertNull(VirtualDisplayTaskMove.find(before, 0, "example.app"))
    }

    @Test fun multiTaskVirtualDisplaySelectsFocusedMatchingOrTopmostTaskCleanly() {
        val background = VirtualDisplayTaskMove.Task(7, 4, "example.app", visible = false, focused = false)
        val visibleTop = VirtualDisplayTaskMove.Task(10, 4, "example.app", visible = true, focused = false)
        val focusedTask = VirtualDisplayTaskMove.Task(11, 4, "example.app", visible = true, focused = true)
        val otherPkg = VirtualDisplayTaskMove.Task(9, 4, "other.pkg", visible = true, focused = false)

        // Prefers focused matching task over other tasks of the same package.
        assertEquals(
            focusedTask,
            VirtualDisplayTaskMove.find(listOf(background, visibleTop, otherPkg, focusedTask), 4, "example.app"),
        )
        // Without focus flag, prefers topmost visible matching task instead of returning null.
        assertEquals(
            visibleTop,
            VirtualDisplayTaskMove.find(listOf(background, visibleTop, otherPkg), 4, "example.app"),
        )
        // If target package redirected to another package on the virtual display, selects focused/topmost task on that display.
        val redirected = VirtualDisplayTaskMove.Task(12, 4, "com.oauth.browser", visible = true, focused = true)
        assertEquals(
            redirected,
            VirtualDisplayTaskMove.find(listOf(otherPkg, redirected), 4, "example.app"),
        )
    }

    @Test fun reopeningSamePackageIsNotAnOriginalTaskMove() {
        val source = VirtualDisplayTaskMove.Task(7, 4, "example.app")
        assertTrue(VirtualDisplayTaskMove.verified(source, listOf(source.copy(displayId = 0))))
        assertFalse(VirtualDisplayTaskMove.verified(source, listOf(source, source.copy(id = 9, displayId = 0))))
        assertFalse(VirtualDisplayTaskMove.verified(source, listOf(source.copy(displayId = 0, packageName = "other"))))
        assertFalse(VirtualDisplayTaskMove.verified(source, emptyList()))
    }
}
