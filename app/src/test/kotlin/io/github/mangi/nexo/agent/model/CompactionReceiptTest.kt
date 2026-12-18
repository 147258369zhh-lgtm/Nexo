package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CompactionReceiptTest {
    private fun summary(text: String) = JSONObject().put("_nexo_context_summary", true).put("content", text)

    @Test fun onlyNewRangesAreDisplayedAndToolBodiesNeverLeakIntoReceiptsOrLogs() {
        val before = JSONArray().put(summary("旧摘要"))
        val after = JSONArray().put(summary("旧摘要")).put(summary("新摘要甲")).put(summary("新摘要乙"))
            .put(JSONObject().put("role", "tool").put("content", "private result"))
        val result = CompactionReceipt.describe(before, after, 0, "")
        assertEquals("新摘要甲\n\n新摘要乙", result)
        val event = AgentEvent.ContextCompaction("round", "completed", summary = result)
        assertFalse(event.toLogLine().contains("新摘要"))
        assertFalse(event.toString().contains("新摘要"))
        val micro = CompactionReceipt.describe(after, after, 3, "MICRO_COMPACTED")
        assertTrue(micro.contains("3 条"))
        assertFalse(micro.contains("private result"))
        assertFalse(micro.contains("旧摘要"))
    }
}
