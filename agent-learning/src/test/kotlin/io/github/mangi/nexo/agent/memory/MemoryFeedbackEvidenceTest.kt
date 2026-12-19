package io.github.mangi.nexo.agent.memory

import org.junit.Assert.*
import org.junit.Test

class MemoryFeedbackEvidenceTest {
    @Test fun observationsRequireTheSameRoundIdAndToolAndAreConsumedOnce() {
        val start = NexoMemoryWorkspace.ToolReceipt(1, "id", "read_file", started = true)
        val failed = start.copy(started = false, failureCode = "FILE_CHANGED")
        for (other in listOf(failed.copy(name = "stat_file"), failed.copy(round = 2), failed.copy(toolCallId = "other"))) {
            assertTrue(NexoMemoryWorkspace.evaluateLessons(listOf(start, other)).isEmpty())
        }
        assertTrue(NexoMemoryWorkspace.evaluateLessons(listOf(start, failed.copy(failureCode = null), failed)).isEmpty())
        assertEquals("文件读取一致性", NexoMemoryWorkspace.evaluateLessons(listOf(start, failed)).single().topic)
    }
}
