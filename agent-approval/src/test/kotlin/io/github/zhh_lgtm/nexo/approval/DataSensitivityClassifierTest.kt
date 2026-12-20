package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataSensitivityClassifierTest {

    @Test
    fun classifiesPrivateReadOnlyToolsPerSection14() {
        val privateTools = listOf(
            "wifi_credentials",
            "read_sms_code",
            "get_clipboard",
            "search_clipboard_history",
            "search_contacts",
            "search_messages",
            "search_call_history",
            "recent_notifications",
            "search_notification_history",
            "search_bills",
            "summarize_bills",
            "search_personal_orders",
            "search_system_memories",
            "search_coloros_memories",
            "get_current_location",
        )
        for (tool in privateTools) {
            assertEquals(tool, DataSensitivity.PRIVATE_READ_ONLY, DataSensitivityClassifier.classifyTool(tool))
            assertTrue(tool, DataSensitivityClassifier.isPrivateReadOnly(tool))
        }
        assertEquals(
            DataSensitivity.PRIVATE_READ_ONLY,
            DataSensitivityClassifier.classifyTool("get_current_context", JSONObject().put("include_location", true)),
        )
        assertEquals(
            DataSensitivity.PRIVATE_READ_ONLY,
            DataSensitivityClassifier.classifyTool("get_current_context", """{"include_location":true}"""),
        )
    }

    @Test
    fun classifiesFilesTerminalScreenBrowserMcpAndMemoryAsNormal() {
        val normalTools = listOf(
            "read_file",
            "write_file",
            "edit_file",
            "search_files",
            "read_image",
            "get_logcat",
            "terminal",
            "observe_screen",
            "browser_use",
            "mcp_github_search",
            "memory_get",
            "memory_write",
            "get_current_context",
        )
        for (tool in normalTools) {
            assertEquals(tool, DataSensitivity.NORMAL, DataSensitivityClassifier.classifyTool(tool))
            assertFalse(tool, DataSensitivityClassifier.isPrivateReadOnly(tool))
        }
        assertEquals(
            DataSensitivity.NORMAL,
            DataSensitivityClassifier.classifyTool("get_current_context", """{"include_location":false}"""),
        )
    }

    @Test
    fun redactsPrivateReadOnlyOutputForPersistenceWhilePreservingNormalOutput() {
        val redacted = DataSensitivityClassifier.redactOutputForPersistence("read_sms_code", "验证码 482910")
        assertFalse(redacted.contains("482910"))
        assertTrue(redacted.contains("已脱敏"))

        val normal = DataSensitivityClassifier.redactOutputForPersistence("read_file", "fun main() {}")
        assertEquals("fun main() {}", normal)
    }
}
