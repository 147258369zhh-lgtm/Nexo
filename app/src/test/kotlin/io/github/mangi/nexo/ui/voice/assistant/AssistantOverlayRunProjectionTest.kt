package io.github.mangi.nexo.ui.voice.assistant

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.voice.NexoVoicePhase
import io.github.mangi.nexo.agent.voice.NexoVoiceStatus
import io.github.mangi.nexo.agent.voice.NexoVoiceUiState
import io.github.mangi.nexo.application.conversation.AgentMessageUi
import io.github.mangi.nexo.application.conversation.SystemNoticeCode
import io.github.mangi.nexo.application.conversation.SystemNoticeMessageUi
import io.github.mangi.nexo.application.conversation.UserMessageUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AssistantOverlayRunProjectionTest {
    @Test
    fun approvalSuspensionDoesNotLeaveAFailureOrDuplicateNotice() {
        val projection = AssistantOverlayRunProjection()
        val result = AgentRuntimeWire.RunResult("voice", false, "", "internal",
            failureCode = "WAITING_FOR_APPROVAL")
        val first = projection.finishRun("voice", result, emptyList())
        val notice = projection.finishRun("voice", result, first).single() as SystemNoticeMessageUi
        assertEquals(SystemNoticeCode.ApprovalWaiting, notice.code)
        assertNull(notice.detail)
    }

    @Test
    fun adjacentDeltasAreCoalescedAndStoppedTextRemainsVisible() {
        val projection = ComposeAssistantOverlayViewFactory.createProjection()
        val anotherWindow = ComposeAssistantOverlayViewFactory.createProjection()
        fun delta(text: String) = AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, text.length, text)

        assertNull(projection.appendDelta("run", delta("one")))
        assertNull(projection.appendDelta("run", delta(" two")))
        assertNull(anotherWindow.flushDelta("run"))
        val state = projection.applyEvent("run", requireNotNull(projection.flushDelta("run")), NexoVoiceUiState())
        val message = projection.stopRun("run", state.messages).filterIsInstance<AgentMessageUi>().single()

        assertEquals("one two", message.content)
        assertFalse(message.isStreaming)
        assertNull(projection.flushDelta("run"))
    }

    @Test
    fun supplementIsProjectedOnceAndFailureRetainsItsNotice() {
        val projection = AssistantOverlayRunProjection()
        val supplement = AgentEvent.UserSupplementReceived(index = 2, text = "one more detail")
        val once = projection.applyEvent("run", supplement, NexoVoiceUiState())
        val twice = projection.applyEvent("run", supplement, once)
        val failed = projection.applyEvent("run", AgentEvent.RunFailed("unavailable"), twice)
        val result = AgentRuntimeWire.RunResult("run", ok = false, content = "", error = "unavailable")
        val messages = projection.finishRun("run", result, failed.messages)

        assertEquals(NexoVoicePhase.ERROR, failed.phase)
        assertEquals(NexoVoiceStatus.Failed("unavailable"), failed.status)
        assertEquals("one more detail", messages.filterIsInstance<UserMessageUi>().single().content)
        val notice = messages.filterIsInstance<SystemNoticeMessageUi>().single()
        assertEquals(SystemNoticeCode.RuntimeFailed, notice.code)
        assertEquals("unavailable", notice.detail)
    }
}
