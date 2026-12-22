package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest

/** Run-owned callbacks. No permission, privacy or cancellation state is copied into a shell. */
class CliRunBoundary(
    val active: () -> Boolean,
    val allows: (String) -> Boolean,
    val mode: () -> AgentPermissionMode?,
    val sensitive: () -> Boolean,
    val recordPrivateRead: () -> Unit,
    val onFinish: (() -> Unit) -> Unit,
)

internal object CliCommandBoundary {
    private val personal = mapOf(
        "notifications" to "search_notification_history",
        "usage" to "app_usage_summary",
        "activity" to "recent_app_activity",
        "location" to "get_current_location",
        "contacts" to "search_contacts",
        "messages" to "search_messages",
        "calls" to "search_call_history",
        "files" to "search_files",
        "downloads" to "search_downloads",
        "bills" to "search_bills",
        "todos" to "search_todos",
        "orders" to "search_personal_orders",
        "memories" to "search_system_memories",
        "places" to "search_saved_places",
    )

    fun tool(request: CliBridgeRequest): String = with(request) {
        when (namespace) {
            "personal" -> personal[action]
            "app" -> if (action == "launch") "launch_app" else "search_apps"
            "intent" -> "open_uri"
            "calendar" -> when (action) {
                "list" -> "list_calendars"
                "events" -> "search_calendar_events"
                "read" -> "read_calendar_event"
                else -> "create_calendar_event"
            }
            "note" -> if (action == "search") "search_notes" else "${action}_note"
            "clipboard" -> if (action == "get") "get_clipboard" else "set_clipboard"
            "mail" -> if (action == "inbox") "mail_check_inbox" else "mail_list_accounts"
            "drive" -> if (action == "list") "drive_list_folder" else "drive_status"
            "memory" -> if (action == "append") "memory_write" else "memory_get"
            "web" -> if (action == "fetch") "fetch_url" else "web_search"
            "browser" -> "browser_use"
            "device" -> when (action) {
                "network" -> "network_info"
                "status", "battery" -> "device_status"
                "env" -> "get_device_environment"
                "memory-apps" -> "top_memory_apps"
                "storage-apps" -> "top_storage_apps"
                "alarms" -> "list_alarms"
                "display" -> "get_display_state"
                "sound" -> "get_sound_state"
                "flashlight" -> "get_flashlight"
                "inspect-app" -> "inspect_app"
                "logcat" -> "get_logcat"
                "set-dnd" -> "set_do_not_disturb"
                "set-flashlight", "set-volume", "set-brightness", "set-alarm", "set-timer" -> action.replace('-', '_')
                else -> null
            }
            "knowledge" -> when (action) {
                "read" -> "knowledge_read_section"
                "query", "tables" -> "knowledge_table_query"
                else -> "knowledge_search"
            }
            "share" -> "deliver_file"
            "bus" -> "connector_call"
            "mcp" -> "mcp_call"
            "automation" -> "automation_manage"
            "control" -> "nexo_control"
            "workflow" -> if (action == "goal") "goal_manage" else "plan_manage"
            "notify" -> if (action == "list") "search_notification_history" else "notify"
            "speech" -> if (action == "tts") "voice_synthesize" else "speech_asr"
            "embed" -> "local_embed"
            else -> null
        } ?: "${namespace}_${action.replace('-', '_')}"
    }

    fun tools(request: CliBridgeRequest): Set<String> = buildSet {
        add(tool(request))
        if (request.namespace == "workflow" && request.action == "status") add("goal_manage")
        nested(request)?.let(::add)
    }

    fun nested(request: CliBridgeRequest): String? = with(request) {
        when {
            namespace in setOf("bus", "mcp") && action == "call" ->
                args["tool"] ?: positional.getOrNull(1)
            namespace == "control" && action == "execute" -> args["id"] ?: positional.firstOrNull()
            namespace == "plugin" && action == "invoke" -> args["tool"] ?: positional.getOrNull(1)
            else -> null
        }?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
    }

    fun canExport(request: CliBridgeRequest) = with(request) {
        when (namespace) {
            "llm" -> action != "models"
            "browser" -> action in setOf("open", "click", "type", "scroll")
            "mcp", "bus" -> action == "call"
            "control", "plugin", "automation" -> action in setOf("execute", "invoke", "run")
            "app" -> action == "launch"
            "speech", "web", "share", "intent", "embed", "vision", "mail", "drive" -> true
            else -> false
        }
    }
}
