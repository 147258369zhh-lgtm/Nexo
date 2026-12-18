package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.run.RunTurnContinuation.ToolBatchProgress.*
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolBatchProgressTrackerTest {
    private val tracker = ToolBatchProgressTracker()
    private fun batch(vararg values: String, args: String = "key", file: Boolean = false) =
        tracker.afterBatch(values.toList(), { file }, { "read" }, { args }, { it })

    @Test fun changingSuffixCountsAsProgressEvenBeyondAnEncodingBoundary() {
        val prefix = "x".repeat(33000)
        repeat(8) { assertEquals(CONTINUE, batch(prefix + it)) }
        val same = prefix + "end"
        assertEquals(listOf(CONTINUE, CONTINUE, CONTINUE, GUIDE, CONTINUE, STOP), List(6) { batch(same) })
    }

    @Test fun orderArgumentsSteeringAndFileChecksResetStreak() {
        repeat(3) { batch("a", "b") }
        assertEquals(CONTINUE, batch("b", "a"))
        repeat(2) { batch("b", "a") }
        assertEquals(CONTINUE, batch("b", "a", args = "other"))
        repeat(3) { batch("a") }
        assertEquals(CONTINUE, batch("a", file = true))
        repeat(3) { assertEquals(CONTINUE, batch("a")) }
        tracker.reset()
        repeat(3) { assertEquals(CONTINUE, batch("a")) }
        assertEquals(CONTINUE, batch("a", args = ""))
        assertEquals(CONTINUE, batch("a"))
    }
}
