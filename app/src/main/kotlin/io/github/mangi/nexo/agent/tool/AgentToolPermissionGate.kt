package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentPhoneToolCatalog
import io.github.mangi.nexo.agent.context.PersonalSearchTools
import org.json.JSONObject

/** Rechecks live Root, device and memory permissions at the last shared pre-execution boundary. */
internal class AgentToolPermissionGate(
    private val rootAvailable: () -> Boolean,
    private val directEnabled: () -> Boolean,
    private val sensitiveReadEnabled: () -> Boolean,
    private val sensitiveActionEnabled: () -> Boolean,
    private val memoryPermissionError: suspend (String) -> AgentToolProtocol.ToolResult?,
) {
    suspend fun preflight(name: String, args: JSONObject): AgentToolProtocol.ToolResult? {
        if (AgentToolRequirements.find(name) != null && AgentToolRequirements.rootDenied(name, args, rootAvailable())) {
            return failure(name, "ROOT_REQUIRED", "此操作需要 Root 授权，本次未执行", sensitive = false)
        }
        return deviceError(name) ?: memoryPermissionError(name)
    }

    fun deviceError(name: String): AgentToolProtocol.ToolResult? {
        val error = when {
            name in DEVICE_DIRECT_TOOL_NAMES && !directEnabled() ->
                Triple("DEVICE_DIRECT_TOOLS_DISABLED", "请先启用设备直达工具", false)
            name in DEVICE_SENSITIVE_READ_TOOL_NAMES && !sensitiveReadEnabled() ->
                Triple("DEVICE_SENSITIVE_READ_TOOLS_DISABLED", "请先允许读取敏感设备信息", true)
            name in DEVICE_SENSITIVE_ACTION_TOOL_NAMES && !sensitiveActionEnabled() ->
                Triple("DEVICE_SENSITIVE_ACTION_TOOLS_DISABLED", "请先允许敏感设备操作", true)
            else -> null
        } ?: return null
        return failure(name, error.first, error.second, error.third)
    }

    private fun failure(name: String, code: String, message: String, sensitive: Boolean) =
        AgentToolProtocol.ToolResult(
            content = JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
            sensitive = sensitive || name in DEVICE_SENSITIVE_READ_TOOL_NAMES || name in DEVICE_SENSITIVE_ACTION_TOOL_NAMES,
            boundarySensitive = false,
        )

    companion object {
        private val DEVICE_DIRECT_TOOL_NAMES = AgentPhoneToolCatalog.direct + setOf(
            "set_alarm", "set_timer", "device_status", "inspect_app", "network_info",
            "top_memory_apps", "top_storage_apps", "media_control", "set_volume",
        )
        private val DEVICE_SENSITIVE_READ_TOOL_NAMES = PersonalSearchTools.names + AgentPhoneToolCatalog.reads + setOf(
            "search_notes", "search_system_memories", "get_setting", "wifi_credentials", "recent_notifications",
            "search_notification_history", "recent_app_activity", "app_usage_summary", "get_current_location",
            "get_device_environment", "list_alarms", "list_active_timers", "search_clipboard_history",
            "get_health_summary", "read_sms_code", "get_logcat", "search_media", "search_audio",
            "search_recordings", "search_files", "search_calendar_events", "search_contacts", "search_call_history",
            "search_messages", "search_downloads", "search_coloros_notes", "search_coloros_recordings",
            "search_recording_summaries", "search_coloros_memories", "search_saved_places", "search_personal_orders",
            "search_qq_chat_images", "search_wechat_chat_images",
        )
        private val DEVICE_SENSITIVE_ACTION_TOOL_NAMES = AgentPhoneToolCatalog.writes + setOf(
            "set_setting", "set_device_state", "app_state_control",
        )
        val TOOL_NAMES: Set<String> = DEVICE_DIRECT_TOOL_NAMES + DEVICE_SENSITIVE_READ_TOOL_NAMES + DEVICE_SENSITIVE_ACTION_TOOL_NAMES
    }
}
