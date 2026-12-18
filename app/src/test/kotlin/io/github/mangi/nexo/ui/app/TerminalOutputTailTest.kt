package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.runtime.AgentRuntimeImageTransfer
import org.junit.Assert.*
import org.junit.Test

class TerminalOutputTailTest {
    @Test fun longOutputRetainsLastLineAndDoesNotSplitUnicode() {
        val log = "x".repeat(80_000) + "\nfinished"
        assertTrue(terminalOutputTail(log, 64_000).endsWith("finished"))
        assertEquals("abc", terminalOutputTail("a🍀abc", 4))
        assertEquals("done", terminalOutputTail("done", 64_000))
    }

    @Test fun imageStagingUsesLongBytesAndKeepsSmallReserve() {
        AgentRuntimeImageTransfer.checkStagingCapacity(9L shl 30, 4L shl 30)
        assertThrows(AgentRuntimeImageTransfer.ImageTransferException::class.java) {
            AgentRuntimeImageTransfer.checkStagingCapacity(4L shl 30, 4L shl 30)
        }
        assertThrows(AgentRuntimeImageTransfer.ImageTransferException::class.java) {
            AgentRuntimeImageTransfer.checkStagingCapacity(500, Long.MAX_VALUE)
        }
    }
}
