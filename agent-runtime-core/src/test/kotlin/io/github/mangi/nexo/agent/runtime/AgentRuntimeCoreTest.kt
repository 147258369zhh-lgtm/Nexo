package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
import io.github.mangi.nexo.core.toSafeLogToken
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRuntimeCoreTest {
    @Test
    fun wireBoundedTextTruncatesLongStringsWithHeadAndTail() {
        val raw = "A".repeat(40) + "B".repeat(40)
        val bounded = AgentWireText.boundedText(raw, 30)
        assertTrue(bounded.length <= 30)
        assertTrue(bounded.startsWith("A"))
        assertTrue(bounded.endsWith("B"))
        assertTrue(bounded.contains("...(truncated)..."))
    }

    @Test
    fun agentEventLogFormatSanitizesTokensAndAccessibilityPhase() {
        val event = AgentEvent.AccessibilityWaiting(outage = 2, phase = AccessibilityWaitPhase.RESTORED)
        assertTrue(event.toLogLine().contains("restored"))
        assertEquals("unknown", "bad token\nnewline".toSafeLogToken())
        assertEquals("ok_tool-1.2", "ok_tool-1.2".toSafeLogToken())
    }

    @Test
    fun runDataBoundaryTracksSensitiveReads() {
        val boundary = RunDataBoundary()
        assertEquals(DataSensitivity.NORMAL, boundary.sensitivity())
        boundary.recordResult("search_messages", "您的验证码是 482910，5分钟内有效", sensitive = true)
        assertTrue(boundary.containsSensitiveData())
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, boundary.sensitivity())
    }
}
