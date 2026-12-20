package io.github.mangi.nexo.agent.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccessibilityClickRelocationPolicyTest {
    private val target = AccessibilityClickRelocationPolicy.Candidate(
        1, "app", "Button", "app:id/open", "Open", "", false, false, 10, 20, 90, 60,
    )

    @Test fun relativeMotionRequiresStrongSemanticsAndOverlap() {
        val shifted = target.copy(top = 32, bottom = 72)
        assertEquals(0, AccessibilityClickRelocationPolicy.select(target, listOf(shifted)))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(shifted.copy(top = 80, bottom = 120))))
        assertNull(AccessibilityClickRelocationPolicy.select(target.copy(viewId = ""), listOf(shifted.copy(viewId = ""))))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(shifted, target)))
    }

    @Test
    fun requiresUniqueMatchingSemanticsAndRejectsResizing() {
        assertEquals(0, AccessibilityClickRelocationPolicy.select(target, listOf(target)))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(target, target.copy(top = 80))))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(target.copy(top = 21))))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(target.copy(text = "Send"))))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(target.copy(packageName = "other"))))
        assertNull(AccessibilityClickRelocationPolicy.select(target, listOf(target.copy(password = true))))
        assertNull(AccessibilityClickRelocationPolicy.select(target.copy(editable = true), listOf(target)))
    }
}
