package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import org.json.JSONObject

/**
 * Canonical §1.4 data-sensitivity classifier (pure Kotlin, zero Android imports).
 *
 * PRIVATE_READ_ONLY covers ONLY high-privacy personal data:
 * - passwords / credentials (`wifi_credentials`, password/credential reads)
 * - SMS verification codes (`read_sms_code`)
 * - clipboard (`get_clipboard`, `search_clipboard_history`)
 * - contacts (`search_contacts`)
 * - SMS / call logs / notifications (`search_messages`, `search_call_history`,
 *   `recent_notifications`, `search_notification_history`)
 * - personal bills / orders (`search_bills`, `summarize_bills`, `search_personal_orders`)
 * - synchronized personal system memories (`search_system_memories`, `search_coloros_memories`)
 * - precise location (`get_current_location`, `get_current_context` with `include_location=true`)
 *
 * NORMAL explicitly includes files/code, terminal, `observe_screen`, `browser_use`, `mcp_*`, `memory_*`.
 */
object DataSensitivityClassifier {

    private val ALWAYS_PRIVATE_READ_ONLY_TOOLS = setOf(
        "wifi_credentials",
        "read_password",
        "get_password",
        "read_credentials",
        "get_credentials",
        "read_sms_code",
        "get_clipboard",
        "read_clipboard",
        "search_clipboard_history",
        "search_contacts",
        "read_contacts",
        "get_contact",
        "search_messages",
        "read_sms",
        "search_call_history",
        "recent_notifications",
        "search_notification_history",
        "read_notifications",
        "search_bills",
        "summarize_bills",
        "search_personal_orders",
        "search_system_memories",
        "search_coloros_memories",
        "get_current_location",
        "get_location",
    )

    private val EXPLICITLY_NORMAL_PREFIXES = listOf(
        "mcp_",
        "memory_",
    )

    private val EXPLICITLY_NORMAL_TOOLS = setOf(
        "read_file",
        "write_file",
        "edit_file",
        "create_file",
        "delete_file",
        "search_files",
        "list_files",
        "read_image",
        "get_logcat",
        "terminal",
        "run_command",
        "shell",
        "observe_screen",
        "browser_use",
    )

    fun classifyTool(toolName: String, arguments: JSONObject? = null): DataSensitivity {
        val normalized = toolName.trim().lowercase()
        if (normalized.isEmpty()) return DataSensitivity.NORMAL
        if (normalized in EXPLICITLY_NORMAL_TOOLS || EXPLICITLY_NORMAL_PREFIXES.any(normalized::startsWith)) {
            return DataSensitivity.NORMAL
        }
        if (normalized in ALWAYS_PRIVATE_READ_ONLY_TOOLS) {
            return DataSensitivity.PRIVATE_READ_ONLY
        }
        if (normalized == "get_current_context") {
            return if (arguments?.optBoolean("include_location", false) == true) {
                DataSensitivity.PRIVATE_READ_ONLY
            } else {
                DataSensitivity.NORMAL
            }
        }
        if (normalized == "nexo_control") {
            val capability = arguments?.optString("capability")?.trim()?.lowercase().orEmpty()
            if (capability.contains("credential") || capability.contains("password") || capability.contains("sms_code")) {
                return DataSensitivity.PRIVATE_READ_ONLY
            }
        }
        return DataSensitivity.NORMAL
    }

    fun classifyTool(toolName: String, argumentsJson: String): DataSensitivity {
        val normalized = toolName.trim().lowercase()
        if (normalized == "get_current_context") {
            val includeLocation = runCatching {
                JSONObject(argumentsJson).optBoolean("include_location", false)
            }.getOrElse {
                Regex(""""include_location"\s*:\s*true""", RegexOption.IGNORE_CASE).containsMatchIn(argumentsJson)
            }
            return if (includeLocation) DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL
        }
        if (normalized == "nexo_control" && argumentsJson.isNotBlank()) {
            val parsed = runCatching { JSONObject(argumentsJson) }.getOrNull()
            return classifyTool(toolName, parsed)
        }
        return classifyTool(toolName, null as JSONObject?)
    }

    fun isPrivateReadOnly(toolName: String, arguments: JSONObject? = null): Boolean =
        classifyTool(toolName, arguments) == DataSensitivity.PRIVATE_READ_ONLY

    fun isPrivateReadOnly(toolName: String, argumentsJson: String): Boolean =
        classifyTool(toolName, argumentsJson) == DataSensitivity.PRIVATE_READ_ONLY

    fun redactOutputForPersistence(
        toolName: String,
        output: String,
        argumentsJson: String = "",
    ): String {
        if (output.isBlank()) return output
        return if (isPrivateReadOnly(toolName, argumentsJson)) {
            "[已脱敏：$toolName 私有只读输出不落盘]"
        } else {
            output
        }
    }
}
