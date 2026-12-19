package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.runtime.AgentEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class SubagentStepTrackerTest {
    @Test
    fun tracksOutputAndCompletion() {
        val tracker = SubagentStepTracker(
            "id", "explore", "description", "prompt", "model", "provider", "source",
            "effort", "source", "tools", null, null, false,
        )
        tracker.onChildEvent(AgentEvent.AssistantBlockDelta(
            1, AgentEvent.AssistantBlockKind.TEXT, 0, 5, "hello",
        ))
        assertEquals("hello", tracker.partialOutput())
        tracker.markCompleted("done")
        val completed = tracker.snapshot()
        tracker.onChildEvent(AgentEvent.ToolStarted(2, "late", "read", "late"))
        assertEquals(completed, tracker.snapshot())
        assertEquals("done", tracker.snapshot().output)
        assertEquals(SubagentActivitySnapshot.STATUS_COMPLETED, tracker.snapshot().status)
    }

    @Test
    fun boundedStepsRetainToolTotalsAndRoundReplacements() {
        val tracker = SubagentStepTracker(
            "id", "explore", "description", "prompt", "model", "provider", "source",
            "effort", "source", "tools", null, null, false,
        )
        repeat(71) {
            tracker.onChildEvent(AgentEvent.ToolStarted(1, "id-$it", "read", "read"))
        }
        tracker.onChildEvent(AgentEvent.ToolStarted(1, "id-0", "read", "duplicate"))
        assertEquals(71, tracker.toolCount())
        assertEquals(48, tracker.snapshot().steps.size)
        assertEquals("tool-1-id-23", tracker.snapshot().steps.first().id)
        fun delta(round: Int, text: String) = tracker.onChildEvent(
            AgentEvent.AssistantBlockDelta(round, AgentEvent.AssistantBlockKind.TEXT, 0, text.length, text),
        )
        delta(1, "a".repeat(40_000))
        delta(2, "discard".repeat(4_000))
        tracker.onChildEvent(AgentEvent.AssistantBlockEnd(
            2, AgentEvent.AssistantBlockKind.TEXT, 0, contentChars = 4, replacementContent = "done",
        ))
        assertEquals("a".repeat(11_994) + "\n\ndone", tracker.partialOutput())
        assertEquals("done", tracker.snapshot().output)
        tracker.markCancelled(tracker.partialOutput())
        val stopped = tracker.snapshot()
        delta(3, "late")
        assertEquals(stopped, tracker.snapshot())
    }
}
