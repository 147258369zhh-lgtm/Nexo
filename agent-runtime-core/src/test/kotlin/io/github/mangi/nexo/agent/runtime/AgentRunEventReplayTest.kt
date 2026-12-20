package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunEventReplayTest {
    private val tool = AgentEvent.ToolFinished(1, "call", "fixture", "ok=false", 0, 0, artifactId = "legacy")

    @Test fun legacyStatusNeverAuthorizesAnUnconfirmedAttachment() {
        assertEquals(RecordedToolOutcome.FAILED, tool.recordedOutcome())
        assertEquals(RecordedToolOutcome.UNKNOWN, tool.copy(resultSummary = "待核对").recordedOutcome())
        val inferred = tool.copy(resultSummary = "done")
        assertEquals(RecordedToolOutcome.SUCCESS, inferred.recordedOutcome())
        assertTrue(inferred.confirmedArtifacts().isEmpty())
        val confirmed = tool.copy(success = true)
        assertEquals(RecordedToolOutcome.SUCCESS, confirmed.recordedOutcome())
        assertEquals("legacy", confirmed.confirmedArtifacts().single().id)
        val uncertain = confirmed.copy(effectUnknown = true)
        assertEquals(RecordedToolOutcome.UNKNOWN, uncertain.recordedOutcome())
        assertTrue(uncertain.confirmedArtifacts().isEmpty())
    }

    @Test fun onlyIdsRebuiltByReplayAreRemovedFromTheOldTimeline() {
        val first = RunArtifactReference("one", "one")
        val second = RunArtifactReference("two", "two")
        val events = listOf(
            tool.copy(success = true, artifacts = listOf(first, first, second)),
            tool.copy(success = false, toolCallId = "other"),
            AgentEvent.AssistantReceived(2, 0, "", emptyList(), listOf(second)),
        )
        assertEquals(
            listOf("artifact-run-1-call", "artifact-run-1-call:two", "artifact-run-2-model"),
            replayArtifactMessageIds("run", events).toList(),
        )
    }

    @Test fun onlyNonDeltaListChangesAdvanceTimestamp() {
        val delta = AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, 1, "a")
        val result = replayRunEvents("run", listOf(delta, delta, tool), emptyList<String>()) { event, messages ->
            if (event is AgentEvent.AssistantBlockDelta) messages + event.delta else messages
        }
        assertEquals(listOf("aa"), result.messages)
        assertFalse(result.updateTimestamp)
        assertTrue(replayRunEvents("run", listOf(tool), result.messages) { _, old -> old + "tool" }.updateTimestamp)
    }

    @Test fun requestStartResetsRoundTimingAndCleanupIsScoped() {
        var now = 10L
        val timing = RunMessageTiming { now }
        val id = assistantMessageId("a", 1, 0)
        timing.startRound("a", 1)
        timing.elapsedSeconds(thinkingMessageId("b", 1, 0))
        now = 100L
        timing.startRequest("a", 1)
        now = 150L
        timing.recordText("a", 1, id)
        now = 2100L
        assertEquals(2000L to 50L, timing.elapsedText("a", id, 1))
        timing.clearRun("a")
        assertEquals(null to null, timing.elapsedText("a", id, 1))
        assertEquals(2, timing.finishedThinkingSeconds(thinkingMessageId("b", 1, 0)))
    }

    @Test fun handoffAndReplayShareLegacyIds() {
        assertTrue(isAssistantMessageForRun("assistant-run", "run"))
        assertTrue(isAssistantMessageForRound("assistant-run-1", "run", 1))
        assertFalse(isAssistantMessageForRound("assistant-run-10", "run", 1))
        assertNull("assistant-other-1".assistantRound("run"))
        assertEquals(3, assistantMessageId("run", 3, 0).assistantRound("run"))
        val supplement = AgentUiHandoffPayload.Supplement(5, "input", 123L)
        val handoff = AgentUiHandoffPayload("chat", promptSupplement = supplement)
        assertEquals("user-run-supplement-5", handoff.promptMessageId("run"))
        assertEquals(handoff.promptMessageId("run"), supplementMessageId("run", 5))
    }
}
