package io.github.mangi.nexo.agent.terminal

import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalExecutionProbeTest {
    @Test
    fun startupProbeChecksCoreLinuxToolsThroughShellPath() {
        val script = TerminalExecutionProbe.script("TEST_MARKER")
        listOf("curl", "git", "jq", "python3", "node", "uv", "nexo").forEach { command ->
            assertTrue(script.contains(command))
        }
        assertTrue(script.contains("command -v"))
        assertTrue(script.contains("TEST_MARKER:begin"))
        assertTrue(script.contains("TEST_MARKER:end"))
    }
}
