package io.github.mangi.nexo.agent.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityIdentityFreshnessPolicyTest {
    @Test
    fun liveConfirmationRequiresCompleteUniqueAndUnchangedTarget() {
        fun confirm(strong: Boolean = true, complete: Boolean = true, count: Int = 1,
                    bounds: Boolean = true, targets: Boolean = true) =
            AccessibilityIdentityFreshnessPolicy.canConfirmLiveIdentity(strong, complete, count, bounds, targets)
        assertTrue(confirm())
        assertFalse(confirm(strong = false))
        assertFalse(confirm(complete = false))
        assertFalse(confirm(count = 0))
        assertFalse(confirm(count = 2))
        assertFalse(confirm(bounds = false))
        assertFalse(confirm(targets = false))
    }
}
