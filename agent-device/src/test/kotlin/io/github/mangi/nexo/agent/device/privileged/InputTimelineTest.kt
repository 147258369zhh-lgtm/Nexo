package io.github.mangi.nexo.agent.device.privileged

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InputTimelineTest {
    @Test
    fun deadlinesRemainRelativeToStartAfterDelayedWork() {
        var now = 0L
        val waits = mutableListOf<Long>()
        val timeline = InputTimeline({ now }, { nanos -> waits.add(nanos); now += nanos })
        timeline.awaitOffsetMillis(10)
        now += 4_000_000L
        timeline.awaitOffsetMillis(20)
        assertEquals(listOf(10_000_000L, 6_000_000L), waits)
    }

    @Test
    fun interruptionCancelsAtLastPosition() {
        val events = mutableListOf<Triple<Int, Float, Float>>()
        assertThrows(InterruptedException::class.java) {
            injectGestureTimeline(0f, 0f, 10f, 20f, 100, 2, { offset ->
                if (offset == 100L) throw InterruptedException()
            }) { action, x, y -> events.add(Triple(action, x, y)) }
        }
        assertEquals(listOf(Triple(0, 0f, 0f), Triple(2, 5f, 10f), Triple(3, 5f, 10f)), events)
    }

    @Test
    fun tapHasDownAndUpWithoutMoves() {
        val events = mutableListOf<Int>()
        val deadlines = mutableListOf<Long>()
        injectGestureTimeline(1f, 2f, 1f, 2f, 40, 0, { deadlines.add(it) }) { action, _, _ -> events.add(action) }
        assertEquals(listOf(40L), deadlines)
        assertEquals(listOf(0, 1), events)
    }
}
