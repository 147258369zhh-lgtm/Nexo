package io.github.mangi.nexo.agent.model

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelToolRejectionTest {
    @Test fun rejectionIsAStableFailureReceiptAndPreservesSensitivityClassification() {
        val normal = ModelToolRejection.result(AgentToolProtocol.ToolCall("a", "read_file", "{}"), "TOOL_NOT_AVAILABLE", "当前不可用")
        assertFalse(JSONObject(normal.content).getBoolean("ok"))
        assertEquals("TOOL_NOT_AVAILABLE", JSONObject(normal.content).getString("code"))
        assertFalse(normal.sensitive)
        val sensitive = ModelToolRejection.result(AgentToolProtocol.ToolCall("b", "read_clipboard", "{}"), "TOOL_NOT_AVAILABLE", "当前不可用")
        assertTrue(sensitive.sensitive)
    }
}
