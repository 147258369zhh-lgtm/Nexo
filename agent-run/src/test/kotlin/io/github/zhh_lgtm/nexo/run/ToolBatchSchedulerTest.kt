package io.github.zhh_lgtm.nexo.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolBatchSchedulerTest {
    @Test
    fun onlyDistinctReadKeysShareOneParallelRunAndWritesBreakTheRun() {
        val slots: (String) -> ToolBatchSlot = { name ->
            when (name) {
                "read_file" -> ToolBatchSlot(readOnly = true, concurrencyKey = "filesystem")
                "web_search" -> ToolBatchSlot(readOnly = true, concurrencyKey = "network")
                "write_file" -> ToolBatchSlot(readOnly = false, concurrencyKey = null)
                else -> ToolBatchSlot.SERIAL
            }
        }
        val mixed = listOf("read_file", "web_search", "read_file")
        assertEquals(0..2, ToolBatchScheduler.parallelReadRun(mixed, 0, { true }, slots))
        assertNull("A repeated resource key must stay serial", ToolBatchScheduler.parallelReadRun(mixed, 2, { true }, slots))

        val sameKey = listOf("read_file", "read_file")
        assertEquals(0..1, ToolBatchScheduler.parallelReadRun(sameKey, 0, { true }, slots))

        val writeBarrier = listOf("read_file", "write_file", "web_search")
        assertNull("A write must not be bridged by the parallel run", ToolBatchScheduler.parallelReadRun(writeBarrier, 0, { true }, slots))

        assertNull("Unpublished tools never run in parallel", ToolBatchScheduler.parallelReadRun(mixed, 0, { false }, slots))
    }
    @Test fun filesystemReadsShareBatchAndWritesRemainBarriers() {
        val calls = listOf("read_file", "read_file", "stat_file", "grep_files", "read_file", "write_file", "read_file")
        val slots: (String) -> ToolBatchSlot = {
            if (it == "write_file") ToolBatchSlot.SERIAL else ToolBatchSlot(true, "filesystem")
        }
        assertEquals(0..3, ToolBatchScheduler.parallelReadRun(calls, 0, { true }, slots))
        assertNull(ToolBatchScheduler.parallelReadRun(calls, 4, { true }, slots))
        assertNull(ToolBatchScheduler.parallelReadRun(calls, 5, { true }, slots))
    }

}
