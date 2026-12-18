package io.github.mangi.nexo.ui.components

import org.junit.Assert.*
import org.junit.Test

class MobileToolActivityTest {
    @Test fun filenameAndTerminalExitSurviveNarrowSummaries() {
        assertTrue(mobileActivityTitle("读取 /" + "long/".repeat(18) + "报告.md").endsWith("报告.md"))
        val summary = terminalSummary((1..80).joinToString("\n") + "\nexit 2")
        assertEquals(12, summary.lines().size)
        assertTrue(summary.startsWith("1\n2"))
        assertTrue(summary.endsWith("exit 2"))
        assertEquals("ok", terminalSummary("ok"))
    }
}
