package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.toolpermissions.LocalToolRequirement
import io.github.zhh_lgtm.nexo.toolpermissions.LsposedRequirement
import io.github.zhh_lgtm.nexo.toolpermissions.RootRequirement
import io.github.zhh_lgtm.nexo.toolpermissions.ToolSystemAccess
import org.json.JSONArray
import org.json.JSONObject
import android.Manifest
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.model.AgentFileToolCatalog
import io.github.mangi.nexo.agent.model.AgentPhoneToolCatalog
import io.github.mangi.nexo.agent.context.PersonalSearchTools
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime

/** 展示、模型目录与执行边界共同使用的本地工具能力合同。未登记的工具不能发布。 */
internal object AgentToolRequirements {
    fun registeredNames(): Set<String> = definitions.keys
    private val definitions = buildMap {
        fun register(root: RootRequirement, vararg names: String) {
            names.forEach { name ->
                check(put(name, LocalToolRequirement(root)) == null) { "Duplicate tool: $name" }
            }
        }
        register(
            RootRequirement.NONE,
            "goal_manage", "plan_manage", "notepad_manage", "request_user_input",
            "get_current_context", "search_apps", "launch_app", "present_to_user", "open_uri", "browser_use", "web_search", "fetch_url",
            "observe_screen", "release_gui", "tap", "tap_area", "tap_element", "long_press",
            "long_press_element", "swipe", "scroll", "scroll_element", "type_text", "input_text",
            "replace_text", "clear_text", "set_clipboard", "get_clipboard", "paste_text",
            "wait", "wait_for_text", "wait_for_package", "open_system_panel",
            "set_alarm", "set_timer", "device_status", "inspect_app", "media_control", "set_volume",
            "search_notification_history", "recent_app_activity", "app_usage_summary",
            "get_current_location", "get_device_environment", "memory_get", "memory_write",
            "knowledge_search", "knowledge_read_section", "knowledge_table_query", "knowledge_table_upsert",
            "voice_synthesize", "download_media", "cloud_document", "cloud_media",
            "character_memory_get", "character_memory_write",
            "skills_list", "skills_read", "skills_read_resource", "skills_list_curated", "skills_prepare_runtime",
            "skills_inspect_github", "skills_install_from_github",
            "schedule_create", "schedule_list", "schedule_pause", "schedule_delete",
            "automation_manage",
            "scheduled_task_report", "scheduled_task_update_memo",
            "nexo_control",
            "plugin",
            "connector_call",
            "learning_feedback",
        )
        register(
            RootRequirement.PARTIAL,
            "press_key", "network_info", "get_setting", "recent_notifications",
            "search_personal_orders", "terminal", "terminal_job", "terminal_daemon", "read_file", "file_sha256",
            "write_file", "deliver_file", "list_directory", "read_image", "edit_file", "stat_file", "glob_files", "grep_files",
            "make_directory", "copy_file", "move_file", "delete_file",
            "project_workspace_status", "project_workspace_publish",
        )
        register(
            RootRequirement.REQUIRED,
            "top_memory_apps", "top_storage_apps", "wifi_credentials", "read_sms_code",
            "get_logcat", "set_setting", "set_device_state", "app_state_control",
            "list_alarms", "list_active_timers", "get_health_summary", "search_clipboard_history",
            "search_media", "search_audio", "search_recordings", "search_files",
            "search_calendar_events", "search_contacts", "search_call_history", "search_messages",
            "search_downloads", "search_notes", "search_coloros_recordings",
            "search_recording_summaries", "search_system_memories", "search_saved_places",
            "search_qq_chat_images", "search_wechat_chat_images",
        )
        PersonalSearchTools.names.forEach { put(it, LocalToolRequirement(RootRequirement.REQUIRED, colorOs = true)) }
        AgentPhoneToolCatalog.entries.forEach { entry ->
            put(entry.name, LocalToolRequirement(entry.root, colorOs = entry.colorOs,
                systemAccess = if (entry.name.contains("calendar")) {
                    if (entry.write) ToolSystemAccess.CALENDAR_WRITE else ToolSystemAccess.CALENDAR_READ
                } else ToolSystemAccess.NONE))
        }
        put("search_calendar_events", LocalToolRequirement(RootRequirement.PARTIAL, systemAccess = ToolSystemAccess.CALENDAR_READ))
        listOf(
            "observe_screen", "tap", "tap_area", "tap_element", "long_press",
            "long_press_element", "swipe", "scroll", "scroll_element", "type_text", "input_text",
            "replace_text", "clear_text", "paste_text", "press_key", "open_system_panel",
            "wait_for_text", "wait_for_package",
        ).forEach { name -> put(name, getValue(name).copy(accessibility = true)) }
        listOf(
            "observe_screen", "tap", "tap_area", "tap_element", "long_press",
            "long_press_element", "swipe", "scroll", "scroll_element", "input_text",
            "press_key", "open_system_panel", "wait_for_text", "wait_for_package",
        ).forEach { name -> put(name, getValue(name).copy(wirelessAdbFallback = true)) }
        listOf(
            "observe_screen", "launch_app", "present_to_user", "open_uri", "open_system_panel",
            "wait", "wait_for_text", "wait_for_package", "set_clipboard", "get_clipboard",
        ).forEach { name -> put(name, getValue(name).copy(gui = true)) }
        listOf(
            "tap", "tap_area", "tap_element", "long_press", "long_press_element", "swipe",
            "scroll", "scroll_element", "type_text", "input_text", "replace_text", "clear_text",
            "paste_text", "press_key",
        ).forEach { name -> put(name, getValue(name).copy(gui = true, freshObservation = true)) }
        mapOf(
            "recent_notifications" to ToolSystemAccess.NOTIFICATIONS,
            "search_notification_history" to ToolSystemAccess.NOTIFICATIONS,
            "search_personal_orders" to ToolSystemAccess.NOTIFICATIONS,
            "recent_app_activity" to ToolSystemAccess.USAGE,
            "app_usage_summary" to ToolSystemAccess.USAGE,
            "get_current_location" to ToolSystemAccess.LOCATION,
        ).forEach { (name, access) -> put(name, getValue(name).copy(systemAccess = access)) }
        listOf(
            "search_notes", "search_coloros_recordings", "search_recording_summaries",
            "search_system_memories", "search_saved_places",
        ).forEach { name -> put(name, getValue(name).copy(colorOs = true)) }
        // 系统记忆优先使用 Hook 桥接，框架失联时仍有独立的 Root 快照来源。
        listOf("search_system_memories", "search_saved_places", "search_personal_orders").forEach { name ->
            put(name, getValue(name).copy(lsposedRequirement = LsposedRequirement.OPTIONAL))
        }
        // Personal/device integrations use the same contract for model visibility and execution.
        mapOf(
            "search_contacts" to setOf(Manifest.permission.READ_CONTACTS),
            "search_call_history" to setOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_STATE),
            "search_messages" to setOf(Manifest.permission.READ_SMS),
            "read_sms_code" to setOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS),
            "search_media" to setOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO),
            "search_qq_chat_images" to setOf(Manifest.permission.READ_MEDIA_IMAGES),
            "search_wechat_chat_images" to setOf(Manifest.permission.READ_MEDIA_IMAGES),
            "search_audio" to setOf(Manifest.permission.READ_MEDIA_AUDIO),
            "search_recordings" to setOf(Manifest.permission.READ_MEDIA_AUDIO),
            "search_downloads" to setOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO),
            "get_flashlight" to setOf(Manifest.permission.CAMERA),
            "set_flashlight" to setOf(Manifest.permission.CAMERA),
        ).forEach { (name, permissions) ->
            val current = getValue(name)
            put(name, current.copy(androidPermissions = permissions))
        }
        put("set_sound_mode", getValue("set_sound_mode").copy(systemAccess = ToolSystemAccess.NOTIFICATION_POLICY))
    }

    val toolNames: Set<String> get() = definitions.keys

    fun find(name: String): LocalToolRequirement? =
        definitions[PersonalSearchTools.canonical(name)]
            ?: if (name.startsWith("plugin__")) LocalToolRequirement(RootRequirement.NONE) else null

    fun rootRequirement(name: String): RootRequirement =
        requireNotNull(find(name)) { "Missing tool requirements: $name" }.rootRequirement

    fun requiresAccessibility(name: String): Boolean = find(name)?.accessibility == true

    fun supportsWirelessAdbFallback(name: String): Boolean = find(name)?.wirelessAdbFallback == true

    /** Tools that can execute via Tier 1 Root / NexoPrivilegedServer or Tier 2 Wireless ADB when Accessibility is down. */
    fun supportsPrivilegedFallback(name: String): Boolean = supportsWirelessAdbFallback(name)

    fun supportsPrivilegedPaste(
        rootAvailable: Boolean,
        privilegedServerAvailable: Boolean = NexoPrivilegedServerClient.default().currentHealth().isAvailableForRpc,
        wirelessAdbAvailable: Boolean = WirelessAdbRuntime.isLastKnownAvailable(),
    ): Boolean = rootAvailable || privilegedServerAvailable || wirelessAdbAvailable

    fun requiresGuiControl(name: String?): Boolean = name?.let(::find)?.gui == true

    fun requiresGuiControl(name: String?, arguments: JSONObject): Boolean =
        requiresGuiControl(name) || name == "cloud_document" &&
            arguments.optString("operation") == "ocr" &&
            arguments.optString("input_source") == "current_screen"

    fun requiresFreshObservation(name: String): Boolean = find(name)?.freshObservation == true

    fun hasForegroundIntentFallback(name: String?): Boolean = name == "set_alarm" || name == "set_timer"

    fun rootDenied(
        name: String,
        arguments: JSONObject,
        rootAvailable: Boolean,
        privilegedServerAvailable: Boolean = NexoPrivilegedServerClient.default().currentHealth().isAvailableForRpc,
        wirelessAdbAvailable: Boolean = WirelessAdbRuntime.isLastKnownAvailable(),
    ): Boolean {
        if (rootAvailable) return false
        if (rootRequirement(name) == RootRequirement.REQUIRED) return true
        return when (name) {
            "press_key" -> arguments.optString("button").equals("PASTE", ignoreCase = true) &&
                !supportsPrivilegedPaste(rootAvailable, privilegedServerAvailable, wirelessAdbAvailable)
            else -> false
        }
    }

    /** 复制后收窄，不能修改下一轮或另一个 run 共用的原始 Schema。 */
    fun project(
        tools: JSONArray,
        rootAvailable: Boolean,
        privilegedServerAvailable: Boolean = NexoPrivilegedServerClient.default().currentHealth().isAvailableForRpc,
        wirelessAdbAvailable: Boolean = WirelessAdbRuntime.isLastKnownAvailable(),
    ): JSONArray = JSONArray().also { result ->
        val pasteSupported = supportsPrivilegedPaste(rootAvailable, privilegedServerAvailable, wirelessAdbAvailable)
        for (index in 0 until tools.length()) {
            val original = tools.getJSONObject(index)
            val name = original.getJSONObject("function").getString("name")
            val requirement = rootRequirement(name)
            if (!rootAvailable && requirement == RootRequirement.REQUIRED) continue
            val tool = JSONObject(original.toString())
            if (!rootAvailable) projectUnprivileged(tool.getJSONObject("function"), allowPaste = pasteSupported)
            result.put(tool)
        }
    }

    private fun projectUnprivileged(function: JSONObject, allowPaste: Boolean) {
        val properties = function.getJSONObject("parameters").optJSONObject("properties")
        if (function.getString("name") in AgentFileToolCatalog.names + AgentTerminalToolCatalog.names) {
            properties?.optJSONObject("identity")?.put("enum", JSONArray().put("user"))
                ?.put("description", "显式选择宿主身份；当前可用 user（Nexo App UID）。省略时沿用本次运行的默认身份。")
        }
        when (function.getString("name")) {
            "read_image" -> properties?.getJSONObject("path")?.put("description",
                "当前应用有权读取的绝对图片路径、file URI 或已授权的 content URI。")
            "press_key" -> if (!allowPaste) {
                properties?.getJSONObject("button")?.let { button ->
                    val values = button.getJSONArray("enum")
                    button.put("enum", JSONArray().also { allowed ->
                        for (i in 0 until values.length()) {
                            val value = values.getString(i)
                            if (!value.equals("PASTE", ignoreCase = true)) allowed.put(value)
                        }
                    })
                    button.put("description", "无障碍支持的系统按键；输入文本请使用 type_text。")
                }
            }
            "search_personal_orders" -> function.put("description",
                "从用户已授权保存的通知历史检索外卖、购物、快递、票券和出行订单。")
        }
    }
}
