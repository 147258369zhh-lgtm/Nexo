package io.github.mangi.nexo.ui.components

import io.github.mangi.nexo.ui.model.AgentChatMessageUi
import io.github.mangi.nexo.ui.model.AgentMessageUi
import io.github.mangi.nexo.ui.model.UserMessageUi
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import io.github.zhh_lgtm.nexo.ui.chat.AgentTimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkflowMessageAnchorTest {
    @Test
    fun originalQuestionTakesPrecedenceOverInterruptionAndLaterMessages() {
        val part = UserInputPart("p1", "ask", "选择来源", listOf("手机", "仓库"), false)
        val entries = listOf<AgentTimelineEntry<AgentChatMessageUi>>(
            AgentTimelineEntry.Message("question", AgentMessageUi("assistant-run-1", "", contentParts = listOf(part))),
            AgentTimelineEntry.Message("stopped", AgentMessageUi("interrupted-run", "已中断")),
            AgentTimelineEntry.Message("later", UserMessageUi("user2", "下一条消息")),
        )
        assertEquals("question", decisionAnchor(entries, "run", "ask"))
        assertEquals("stopped", decisionAnchor(entries, "run", "legacy"))
        assertNull(decisionAnchor(entries, "other", "unknown"))
    }

    @Test
    fun toolOnlyHistoryLocatesTheRightGroup() {
        val entries = listOf(
            AgentTimelineEntry.WorkProcess("work", listOf(AgentMessageUi("run-tool-1", ""))),
            AgentTimelineEntry.Message("other", AgentMessageUi("assistant-second-1", "")),
        )
        assertEquals("work", decisionAnchor(entries, "run", "ask"))
    }
}
