package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.device.ScrollDirection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NestedScrollTest {
    @Test fun outerContainerOnlyReceivesAnUnconsumedScroll() {
        val boundary = ScrollActionResult.boundary(ScrollDirection.DOWN, "ACTION_SCROLL_DOWN", 3, 100)
        assertTrue(boundary.canBubbleScroll())
        assertTrue(ScrollActionResult.failure(ScrollDirection.DOWN, "AXIS_MISMATCH", "").canBubbleScroll())
        assertFalse(boundary.copy(moved = true).canBubbleScroll())
        assertFalse(boundary.copy(atBoundary = false).canBubbleScroll())
        assertFalse(boundary.copy(code = "ACTION_OUTCOME_UNKNOWN").canBubbleScroll())
        assertFalse(boundary.copy(ok = false, code = "DISPLAY_LEASE_EXPIRED").canBubbleScroll())
    }
}
