package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.ui.graphics.vector.ImageVector

internal fun iconForTool(toolId: String): ImageVector = when (toolId) {
    "goal_manage" -> NexoIcons.Flag
    "phone_macro" -> NexoIcons.TouchApp
    "project_git" -> NexoIcons.AccountTree
    "plan_manage" -> NexoIcons.AccountTree
    "request_user_input" -> NexoIcons.ChatBubble
    "memory_search" -> NexoIcons.Psychology
    "conversation_history" -> NexoIcons.ChatBubble
    "automation_manage" -> NexoIcons.AccountTree
    "observe", "observe_screen" -> NexoIcons.DocumentScanner
    "click", "tap", "tap_element" -> NexoIcons.AdsClick
    "tap_area" -> NexoIcons.MyLocation
    "long_press", "long_press_element" -> NexoIcons.TouchApp
    "swipe" -> NexoIcons.OpenWith
    "scroll", "scroll_element" -> NexoIcons.SwapVert
    "clipboard", "paste_text" -> NexoIcons.ContentPasteGo
    "get_clipboard", "set_clipboard" -> NexoIcons.ContentPaste
    "type_text", "input_text" -> NexoIcons.Keyboard
    "replace_text" -> NexoIcons.FindReplace
    "clear_text" -> NexoIcons.MirroredBackspace
    "wait", "wait_text", "wait_for_text", "wait_for_package" -> NexoIcons.Schedule
    "search_apps" -> NexoIcons.Search
    "get_current_context" -> NexoIcons.Smartphone
    "open_app", "launch_app" -> NexoIcons.Apps
    "open_uri" -> NexoIcons.MirroredOpenInNew
    "browser_use", "网页浏览" -> NexoIcons.Language
    "web_search", "web_search_call", "网页搜索" -> NexoIcons.TravelExplore
    "browser_read" -> NexoIcons.MirroredMenuBook
    "fetch_url" -> NexoIcons.MirroredArticle
    "browser_interact" -> NexoIcons.AdsClick
    "browser_screenshot" -> NexoIcons.ScreenshotMonitor
    "file_search", "file_search_call", "文件搜索" -> NexoIcons.MirroredManageSearch
    "code_interpreter", "code_interpreter_call", "代码执行" -> NexoIcons.Terminal
    "computer", "computer_call", "计算机操作" -> NexoIcons.Computer
    "image_generation", "image_generation_call", "图像生成" -> NexoIcons.Image
    "mcp_call", "MCP 工具" -> NexoIcons.Extension
    "connector_call" -> NexoIcons.Hub
    "memory_get", "memory_write", "character_memory_get", "character_memory_write" ->
        NexoIcons.Psychology
    "knowledge_search" -> NexoIcons.Search
    "knowledge_read_section", "knowledge_table_query", "knowledge_table_upsert" ->
        NexoIcons.MirroredMenuBook
    "learning_feedback" -> NexoIcons.Psychology
    "release_gui" -> NexoIcons.Smartphone
    "nexo_control" -> NexoIcons.Tune
    "present_to_user" -> NexoIcons.MirroredOpenInNew
    "press_key" -> NexoIcons.KeyboardCommandKey
    "open_system_panel" -> NexoIcons.WebAsset
    "read_image" -> NexoIcons.Image
    "voice_synthesize" -> NexoIcons.GraphicEq
    "skills_list", "skills_read", "skills_read_resource",
    "skills_list_curated", "skills_inspect_github", "skills_install_from_github", "skills_prepare_runtime",
        -> NexoIcons.Extension
    "set_alarm", "set_timer", "list_alarms", "list_active_timers" ->
        NexoIcons.Alarm
    "schedule_create", "schedule_list", "schedule_pause", "schedule_delete" ->
        NexoIcons.Schedule
    "device_status", "set_device_state", "get_device_environment" ->
        NexoIcons.Smartphone
    "network_info", "wifi_credentials" -> NexoIcons.Wifi
    "media_control" -> NexoIcons.PlayArrow
    "set_volume" -> NexoIcons.MirroredVolumeUp
    "top_memory_apps", "top_storage_apps" -> NexoIcons.Layers
    "read_sms_code" -> NexoIcons.Key
    "recent_notifications", "search_notification_history" -> NexoIcons.Notifications
    "get_setting", "set_setting" -> NexoIcons.Settings
    "inspect_app", "app_state_control" -> NexoIcons.AdminPanelSettings
    "get_logcat" -> NexoIcons.Description
    "get_current_location", "search_saved_places" -> NexoIcons.LocationOn
    "get_health_summary" -> NexoIcons.MonitorHeart
    "recent_app_activity", "app_usage_summary" -> NexoIcons.Insights
    "search_calendar_events" -> NexoIcons.CalendarMonth
    "search_contacts" -> NexoIcons.Contacts
    "search_call_history" -> NexoIcons.Phone
    "search_messages" -> NexoIcons.ChatBubble
    "search_media", "search_qq_chat_images", "search_wechat_chat_images" ->
        NexoIcons.Image
    "search_audio" -> NexoIcons.MusicNote
    "search_recordings", "search_coloros_recordings", "search_recording_summaries" ->
        NexoIcons.Mic
    "search_files" -> NexoIcons.FolderOpen
    "search_downloads" -> NexoIcons.Download
    "search_clipboard_history" -> NexoIcons.ContentPaste
    "search_notes", "search_coloros_notes" -> NexoIcons.MirroredStickyNote2
    "search_system_memories", "search_coloros_memories" -> NexoIcons.Psychology
    "search_personal_orders" -> NexoIcons.ShoppingBag
    "terminal", "terminal_job", "terminal_daemon", "run_command" -> NexoIcons.Terminal
    "subagent", "subagent_profile" -> NexoIcons.Hub
    "read_file", "stat_file" -> NexoIcons.Description
    "write_file", "edit_file" -> NexoIcons.EditNote
    "make_directory" -> NexoIcons.CreateNewFolder
    "project_workspace_status" -> NexoIcons.FolderOpen
    "project_workspace_publish" -> NexoIcons.DriveFileMove
    "copy_file" -> NexoIcons.ContentCopy
    "move_file" -> NexoIcons.DriveFileMove
    "delete_file" -> NexoIcons.DeleteOutline
    "list_directory", "glob_files", "grep_files" -> NexoIcons.FolderOpen
    else -> when {
        toolId in io.github.mangi.nexo.agent.context.PersonalSearchTools.names -> NexoIcons.Insights
        toolId in io.github.mangi.nexo.agent.model.AgentPhoneToolCatalog.names -> when {
            "calendar" in toolId -> NexoIcons.CalendarMonth
            "alarm" in toolId -> NexoIcons.Alarm
            "note" in toolId -> NexoIcons.MirroredStickyNote2
            else -> NexoIcons.Smartphone
        }
        toolId.startsWith("mcp_") -> NexoIcons.Extension
        else -> NexoIcons.Build
    }
}
