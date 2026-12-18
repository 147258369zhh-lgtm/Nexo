package io.github.mangi.nexo.agent.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAccessibilityModuleTest {
    @Test
    fun windowGenerationsTrackAndEvictCleanly() {
        val gens = AccessibilityWindowGenerations(capacity = 2)
        assertEquals(0L, gens.generation(10))
        gens.bump(10)
        val g10 = gens.generation(10)
        assertTrue(g10 > 0L)
        gens.bump(20)
        gens.bump(30)
        assertTrue(gens.generation(10) > g10)
    }
}
