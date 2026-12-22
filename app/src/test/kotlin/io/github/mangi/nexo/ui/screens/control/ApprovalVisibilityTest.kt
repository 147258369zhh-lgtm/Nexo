package io.github.mangi.nexo.ui.screens.control

import org.junit.Assert.*
import org.junit.Test

class ApprovalVisibilityTest {
    @Test fun onlyOwnedHomeOrForegroundGlobalRequestsCanInterrupt() {
        assertTrue(canPresentApproval("A", "r", "A", true, true))
        assertFalse(canPresentApproval("A", "r", "B", true, true))
        assertFalse(canPresentApproval("A", "r", null, true, true))
        assertFalse(canPresentApproval("A", "r", "A", false, true))
        assertFalse(canPresentApproval(null, "r", null, true, true))
        assertFalse(canPresentApproval(null, "", null, true, false))
        assertTrue(canPresentApproval(null, "", null, false, true))
    }
}
