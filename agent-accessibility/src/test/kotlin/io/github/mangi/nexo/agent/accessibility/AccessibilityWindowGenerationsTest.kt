package io.github.mangi.nexo.agent.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityWindowGenerationsTest {
    @Test fun unrelatedWindowDoesNotInvalidateTrackedWindow() {
        val versions = AccessibilityWindowGenerations(2)
        versions.bump(4)
        val captured = versions.generation(4)
        versions.bump(8)
        assertEquals(captured, versions.generation(4))
        versions.bump(4)
        assertTrue(versions.generation(4) > captured)
    }

    @Test fun evictionAndWindowIdReuseNeverReviveStaleObservations() {
        val versions = AccessibilityWindowGenerations(1)
        versions.bump(4)
        val captured = versions.generation(4)
        versions.bump(8)
        assertTrue(versions.generation(4) > captured)
        versions.bump(4)
        assertTrue(versions.generation(4) > captured)
    }
}
