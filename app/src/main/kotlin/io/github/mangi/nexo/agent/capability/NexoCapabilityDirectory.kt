package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.cloud.CloudToolAvailability
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.zhh_lgtm.nexo.application.api.CapabilityActivation
import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/** Lazy model-facing capability directory backed by the existing tool schemas. */
internal class NexoCapabilityDirectory private constructor(context: Context) : CapabilityDirectory {
    private val appContext = context.applicationContext
    /** 目录与恢复判定共用 [NexoToolDescriptors] 的同一份 descriptor，策略不会在两处漂移。 */
    private val schemas: Map<String, JSONObject> get() = NexoToolDescriptors.schemas
    private val descriptors: Map<String, ToolDescriptor> get() = NexoToolDescriptors.byId
    private val active = linkedMapOf<String, CapabilityActivation>()

    private data class CachedCloudConfig(
        val generation: Long,
        val providersSnapshot: List<io.github.mangi.nexo.data.model.ProviderSetting>?,
        val cachedAtNanos: Long,
        val config: CloudToolsRuntimeConfig,
    )

    @Volatile
    private var cachedCloudConfig: CachedCloudConfig? = null

    override fun list(query: String): List<CapabilitySummary> =
        list(query, UnifiedSecretCustodian(appContext))

    internal fun list(
        query: String,
        custodian: UnifiedSecretCustodian,
    ): List<CapabilitySummary> {
        val needle = query.trim()
        val capabilities = AgentToolCapabilities.capture(appContext)
        // Resolve secrets at most once per listing, and only if a cloud tool matches the query.
        val cloudConfig by lazy { currentCloudConfig() }
        val native = synchronized(active) {
            descriptors.values.asSequence()
                .filter { descriptor ->
                    needle.isEmpty() || listOf(descriptor.id, descriptor.namespace, descriptor.shortDescription)
                        .any { it.contains(needle, ignoreCase = true) }
                }
                .map { descriptor ->
                    CapabilitySummary(
                        id = descriptor.id,
                        namespace = descriptor.namespace,
                        description = descriptor.shortDescription,
                        effectClass = descriptor.effectClass,
                        available = capabilities.unavailableCode(descriptor.id) == null &&
                            (!CloudToolAvailability.isCloudTool(descriptor.id) ||
                                cloudConfig?.let { CloudToolAvailability.isAvailable(descriptor.id, it) } == true),
                        active = descriptor.id in active,
                    )
                }
                .toList()
        }
        val projected = projectBusSummaries(needle, custodian)
        return (native + projected)
            .distinctBy(CapabilitySummary::id)
            .sortedWith(compareBy(CapabilitySummary::namespace, CapabilitySummary::id))
    }

    internal fun unifiedRegistrations(
        query: String = "",
        custodian: UnifiedSecretCustodian = UnifiedSecretCustodian(appContext),
    ): List<UnifiedCapabilityRegistration> {
        val needle = query.trim()
        return runCatching {
            UnifiedCapabilityBusRegistry.registrations(appContext, custodian)
        }.getOrDefault(emptyList()).filter { reg ->
            needle.isEmpty() ||
                listOf(reg.registrationId, reg.displayName, reg.namespace, reg.kind.wireValue, reg.endpointSummary)
                    .any { it.contains(needle, ignoreCase = true) } ||
                reg.toolIds.any { it.contains(needle, ignoreCase = true) }
        }
    }

    private fun projectBusSummaries(
        needle: String,
        custodian: UnifiedSecretCustodian,
    ): List<CapabilitySummary> = unifiedRegistrations(query = "", custodian = custodian)
        .asSequence()
        .filter { it.kind != CapabilityBusKind.PLUGIN2 }
        .flatMap { reg ->
            if (reg.toolIds.isNotEmpty()) {
                reg.toolIds.asSequence().map { toolId ->
                    CapabilitySummary(
                        id = toolId,
                        namespace = reg.namespace,
                        description = "${reg.displayName} (${reg.kind.wireValue})",
                        effectClass = NexoToolEffectClassifier.classify(toolId),
                        available = reg.readyForDispatch,
                        active = false,
                    )
                }
            } else {
                sequenceOf(
                    CapabilitySummary(
                        id = reg.registrationId,
                        namespace = reg.namespace,
                        description = "${reg.displayName} (${reg.healthStatus})",
                        effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
                        available = reg.readyForDispatch,
                        active = false,
                    ),
                )
            }
        }
        .filter { summary ->
            needle.isEmpty() || listOf(summary.id, summary.namespace, summary.description)
                .any { it.contains(needle, ignoreCase = true) }
        }
        .toList()

    override fun describe(toolId: String): ToolDescriptor? = descriptors[toolId]

    override fun activate(toolId: String, expiresAt: Long): CapabilityActivation {
        val descriptor = descriptors[toolId] ?: error("Unknown capability: $toolId")
        require(expiresAt > 0) { "Activation expiry must be positive" }
        val unavailable = AgentToolCapabilities.capture(appContext).unavailableCode(descriptor.id)
        require(unavailable == null) { unavailable.orEmpty() }
        if (CloudToolAvailability.isCloudTool(toolId)) {
            require(currentCloudConfig()?.let { CloudToolAvailability.isAvailable(toolId, it) } == true) {
                "CLOUD_TOOL_UNAVAILABLE"
            }
        }
        return CapabilityActivation(descriptor.id, descriptor.inputSchemaRef, expiresAt)
            .also { synchronized(active) { active[toolId] = it } }
    }

    internal fun schema(toolId: String): JSONObject? = schemas[toolId]?.let { JSONObject(it.toString()) }

    internal fun invalidateCloudConfigCache() {
        cachedCloudConfig = null
    }

    internal fun currentCloudConfig(
        nowNanos: Long = System.nanoTime(),
        loader: () -> CloudToolsRuntimeConfig? = {
            runBlocking(Dispatchers.IO) { CloudToolsSettingsRepository.resolveRuntimeConfig(appContext) }
        },
    ): CloudToolsRuntimeConfig? {
        val generation = CloudToolsSettingsRepository.cacheGeneration()
        val providersSnapshot = io.github.mangi.nexo.data.repository.ProviderRepository.cachedProviders()
        cachedCloudConfig?.let { cached ->
            if (cached.generation == generation &&
                cached.providersSnapshot === providersSnapshot &&
                nowNanos - cached.cachedAtNanos in 0L until CLOUD_CONFIG_CACHE_TTL_NANOS
            ) {
                return cached.config
            }
        }
        return try {
            loader()?.also { resolved ->
                if (CloudToolsSettingsRepository.cacheGeneration() == generation) {
                    cachedCloudConfig = CachedCloudConfig(
                        generation = generation,
                        providersSnapshot = providersSnapshot,
                        cachedAtNanos = nowNanos,
                        config = resolved,
                    )
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val CLOUD_CONFIG_CACHE_TTL_NANOS = 3_000_000_000L

        @Volatile
        private var instance: NexoCapabilityDirectory? = null

        fun get(context: Context): NexoCapabilityDirectory = synchronized(this) {
            val app = context.applicationContext
            instance?.takeIf { it.appContext === app } ?: NexoCapabilityDirectory(app).also { instance = it }
        }
    }
}

internal object NexoToolEffectClassifier {
    internal val BROWSER_READ_ONLY_ACTIONS = setOf(
        "inspect", "get_dom_tree", "find_elements", "get_readable", "get_text",
        "get_page_info", "get_console", "get_network", "get_storage",
        "tab_list", "get_downloads", "screenshot", "list_frames",
        "wait_for_selector", "wait_for_network_idle", "wait_for_text",
        "wait_for_url", "wait_for_response",
    )

    /** Small, locally owned allowlist. Unknown shell syntax and external annotations stay denied. */
    fun isProvenReadOnlyCall(toolId: String, arguments: JSONObject): Boolean = when (toolId) {
        "browser_use" -> arguments.optString("action").trim().lowercase() in BROWSER_READ_ONLY_ACTIONS
        "terminal_job" -> arguments.optString("action") in setOf("list", "read", "wait")
        "terminal_daemon" -> arguments.optString("action") in setOf("list", "logs")
        "terminal" -> arguments.optString("action", "exec") == "exec" &&
            arguments.optString("session_id").isBlank() &&
            arguments.optString("command").trim() in READ_ONLY_FIXED_COMMANDS
        else -> false
    }

    /** Returns a tab-scoped concurrency key for `browser_use` calls targeting distinct tabs. */
    fun concurrencyKeyFor(toolId: String, arguments: JSONObject): String? {
        if (toolId != "browser_use") return null
        val tabId = arguments.optString("tab_id").trim()
        return if (tabId.isNotEmpty()) "browser.tab.$tabId" else "browser.active"
    }
    private val READ_ONLY_FIXED_COMMANDS = setOf(
        "/system/bin/pwd", "/system/bin/id", "/system/bin/id -u", "/system/bin/uname", "/system/bin/uname -a",
        "/usr/bin/pwd", "/usr/bin/id", "/usr/bin/id -u", "/usr/bin/uname", "/usr/bin/uname -a",
    )
    private val readOnly = setOf(
        "get_current_context", "device_status", "network_info", "inspect_app", "get_clipboard", "memory_get",
        "character_memory_get", "skills_list", "skills_read", "skills_read_resource",
        "skills_list_curated", "schedule_list", "learning_history", "observe_screen",
        "wait", "wait_for_text", "wait_for_package", "web_search", "fetch_url",
        "read_file", "file_sha256", "list_directory", "stat_file", "glob_files", "grep_files",
        "read_image", "recent_notifications", "search_notification_history", "recent_app_activity",
        "app_usage_summary", "get_current_location", "get_device_environment", "get_setting",
        "memory_search", "conversation_history", "request_user_input",
        "knowledge_search", "knowledge_read_section", "knowledge_table_query",
        "project_workspace_status",
        "mail_list_accounts", "mail_check_inbox", "drive_status", "drive_list_folder",
        // Core device / app diagnostics & cleanup
        "search_apps", "top_memory_apps", "top_storage_apps", "release_gui",
        // Phone state & calendar/note read tools
        "get_flashlight", "get_device_state", "get_display_state", "get_sound_state", "get_hotspot",
        "list_calendars", "read_calendar_event", "read_note",
        // Device sensitive read-only search & diagnostics (RL4 egress still enforced by RunDataBoundary)
        "wifi_credentials", "read_sms_code", "get_logcat", "list_alarms", "list_active_timers",
        "get_health_summary", "search_clipboard_history", "search_media", "search_audio",
        "search_recordings", "search_files", "search_calendar_events", "search_contacts",
        "search_call_history", "search_messages", "search_downloads", "search_notes",
        "search_coloros_recordings", "search_recording_summaries", "search_system_memories",
        "search_saved_places", "search_personal_orders", "search_qq_chat_images", "search_wechat_chat_images",
        "search_coloros_notes", "search_coloros_memories",
        // Personal search read-only tools
        "search_bills", "search_todos", "search_calendar_todos", "search_memory_collections",
        "search_daily_events", "search_flights", "search_hotels", "search_trains",
        "read_personal_item", "summarize_bills",
    )
    /** Only tools whose entire API is read-only can be granted before seeing arguments. */
    fun readOnlyToolIds(): List<String> = readOnly.toList()

    private val gui = setOf(
        "tap", "tap_area", "tap_element", "long_press", "long_press_element", "swipe", "scroll",
        "scroll_element", "type_text", "input_text", "replace_text", "clear_text", "paste_text",
        "press_key", "open_system_panel", "present_to_user", "launch_app", "open_uri", "browser_use",
    )
    private val reversibleWrite = setOf(
        "write_file", "edit_file", "deliver_file", "set_clipboard", "memory_write", "character_memory_write",
        "make_directory", "copy_file", "move_file", "skills_prepare_runtime",
        "schedule_create", "schedule_pause", "schedule_delete", "set_alarm", "set_timer",
        "goal_manage", "plan_manage", "notepad_manage", "knowledge_table_upsert",
        "create_calendar_event", "create_calendar_events", "update_calendar_event", "delete_calendar_event",
        "update_alarm_time", "set_alarm_enabled", "delete_alarm", "create_note", "delete_note",
        "learning_feedback", "subagent", "subagent_profile",
    )
    private val idempotentWrite = setOf(
        "set_volume", "set_device_state", "set_flashlight", "set_brightness",
        "set_screen_timeout", "set_sound_mode", "set_do_not_disturb", "set_hotspot", "media_control",
    )
    private val external = setOf(
        "connector_call", "voice_synthesize", "download_media", "cloud_document", "cloud_media",
        "mail_send",
    )
    private val highRisk = setOf(
        "terminal", "terminal_job", "terminal_daemon", "nexo_control", "plugin", "automation_manage",
        "skills_install_from_github", "skills_inspect_github", "app_state_control", "set_setting",
        "audio_record", "character_memory_generate",
        "delete_file",
        "project_workspace_publish",
    )

    fun isKnownNativeTool(toolId: String): Boolean =
        toolId in readOnly || toolId in gui || toolId in reversibleWrite ||
            toolId in idempotentWrite || toolId in external || toolId in highRisk

    fun classify(toolId: String): EffectClass = when (toolId) {
        in readOnly -> EffectClass.READ
        in gui -> EffectClass.GUI_ACTION
        in reversibleWrite -> EffectClass.REVERSIBLE_WRITE
        in idempotentWrite -> EffectClass.IDEMPOTENT_WRITE
        in external -> EffectClass.EXTERNAL_SIDE_EFFECT
        in highRisk -> EffectClass.HIGH_RISK
        // An external tool's name is not a trustworthy declaration of its side effects.
        else -> EffectClass.HIGH_RISK
    }

    fun replayPolicy(effect: EffectClass): ReplayPolicy = when (effect) {
        EffectClass.READ -> ReplayPolicy.AUTOMATIC
        EffectClass.REVERSIBLE_WRITE, EffectClass.IDEMPOTENT_WRITE -> ReplayPolicy.VERIFY_THEN_RESUME
        EffectClass.DESTRUCTIVE -> ReplayPolicy.NEVER
        EffectClass.NON_IDEMPOTENT_WRITE,
        EffectClass.EXTERNAL_SIDE_EFFECT,
        EffectClass.GUI_ACTION,
        EffectClass.HIGH_RISK,
        -> ReplayPolicy.REQUIRE_USER
    }
}
