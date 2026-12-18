package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.plugin2.Plugin2AgentTool
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONObject

/**
 * Single authoritative classifier shared by tool visibility, lazy discovery, subagent sandboxing,
 * Plan Mode Read-Only enforcement, and execution gating.
 */
internal object ToolEffectResolver {
    enum class ReadOnlySupport {
        /** Entire tool API is read-only. */
        WHOLE_TOOL_READ,
        /** Multi-action tool exposing a locally proven read-only sub-action set (write actions hard-denied in read-only stage). */
        ACTION_SCOPED_READ,
        /** Delegated execution sandboxed to read-only by the runtime (`subagent`). */
        CONTEXT_SANDBOXED,
        /** Planning / user-input coordination tools (`plan_manage`, `goal_manage`, `notepad_manage`). */
        WORKFLOW_PLAN_TOOL,
        /** Mutating, arbitrary-shell, GUI-write, or unverified external tools; hidden and denied in read-only stages. */
        WRITE_ONLY,
    }

    internal val WORKFLOW_TOOLS = setOf("plan_manage", "goal_manage", "notepad_manage")
    internal val NEXO_CONTROL_READ_ACTIONS = setOf("list", "search", "get", "audit")
    internal val AUTOMATION_READ_ACTIONS = setOf("list", "dry_run", "trace")
    internal val SUBAGENT_PROFILE_READ_ACTIONS = setOf("list", "get")
    internal val CLOUD_DOCUMENT_READ_ACTIONS = setOf("file_status", "file_list", "document_status")
    internal val CLOUD_MEDIA_READ_ACTIONS = setOf("image_status", "video_status", "media_tasks")
    internal val WORKFLOW_READ_ACTIONS = setOf("", "status", "read", "revision")
    internal val BROWSER_SENSITIVE_READ_ACTIONS = setOf("get_storage", "get_network")
    internal val BROWSER_NEVER_READ_ONLY_ACTIONS = setOf(
        "export_cookies", "profile_save", "profile_switch", "profile_list", "profile_delete",
        "macro_record_start", "macro_record_stop", "macro_list", "macro_run", "macro_delete",
    )

    private val ACTION_SCOPED_READ_TOOLS = setOf(
        "browser_use",
        "nexo_control",
        "plugin",
        "automation_manage",
        "terminal_job",
        "terminal_daemon",
        "subagent_profile",
        "cloud_document",
        "cloud_media",
        "connector_call",
        "skills_inspect_github",
    )

    fun supportFor(toolId: String, descriptor: ToolDescriptor? = null): ReadOnlySupport {
        if (toolId in WORKFLOW_TOOLS) return ReadOnlySupport.WORKFLOW_PLAN_TOOL
        if (toolId == "subagent") return ReadOnlySupport.CONTEXT_SANDBOXED
        if (toolId in ACTION_SCOPED_READ_TOOLS) return ReadOnlySupport.ACTION_SCOPED_READ
        if (toolId.startsWith("mcp__nexo_") && "_nexo_read_resource_" in toolId) return ReadOnlySupport.WHOLE_TOOL_READ
        // Untrusted third-party plugin and remote A2A tools cannot self-certify READ in Plan Read-Only stages.
        if (toolId.startsWith("plugin__") || toolId.startsWith("a2a_") ||
            descriptor?.hostKind in setOf(HostKind.PLUGIN, HostKind.A2A)
        ) {
            return ReadOnlySupport.WRITE_ONLY
        }
        if (NexoToolEffectClassifier.classify(toolId) == EffectClass.READ) return ReadOnlySupport.WHOLE_TOOL_READ
        // Never allow a forged host descriptor to downgrade a known native write/high-risk tool to READ.
        if (NexoToolEffectClassifier.isKnownNativeTool(toolId)) return ReadOnlySupport.WRITE_ONLY
        if (descriptor?.effectClass == EffectClass.READ &&
            descriptor.hostKind in setOf(HostKind.NATIVE_ANDROID, HostKind.CONNECTOR, HostKind.LINUX, HostKind.SKILLS)
        ) {
            return ReadOnlySupport.WHOLE_TOOL_READ
        }
        return ReadOnlySupport.WRITE_ONLY
    }

    /**
     * Visibility predicate for Plan Mode Read-Only (`PLAN_REVIEW`) and read-only subagent stages.
     * Note: raw `terminal` is strictly [ReadOnlySupport.WRITE_ONLY] and therefore hidden & denied.
     */
    fun isVisibleInReadOnlyStage(
        toolId: String,
        descriptor: ToolDescriptor? = null,
        allowWorkflowTools: Boolean = true,
        allowSubagent: Boolean = true,
    ): Boolean = when (supportFor(toolId, descriptor)) {
        ReadOnlySupport.WHOLE_TOOL_READ -> true
        ReadOnlySupport.ACTION_SCOPED_READ -> true
        ReadOnlySupport.CONTEXT_SANDBOXED -> allowSubagent
        ReadOnlySupport.WORKFLOW_PLAN_TOOL -> allowWorkflowTools
        ReadOnlySupport.WRITE_ONLY -> false
    }

    /**
     * Argument-aware read-only verification used by [NexoExecutionGate], `WorkflowSession`, and retry safety.
     * Any unrecognized action on a mixed tool fails closed (`false`).
     */
    fun isProvenReadOnlyCall(
        toolId: String,
        arguments: JSONObject,
        descriptor: ToolDescriptor? = null,
        allowFixedTerminalRead: Boolean = false,
    ): Boolean {
        if (toolId == "terminal") {
            return allowFixedTerminalRead && NexoToolEffectClassifier.isProvenReadOnlyCall(toolId, arguments)
        }
        val action = arguments.optString("action").trim().lowercase()
        return when (supportFor(toolId, descriptor)) {
            ReadOnlySupport.WHOLE_TOOL_READ -> true
            ReadOnlySupport.CONTEXT_SANDBOXED -> true // Child tools are independently sandboxed to read-only.
            ReadOnlySupport.WORKFLOW_PLAN_TOOL -> action in WORKFLOW_READ_ACTIONS
            ReadOnlySupport.ACTION_SCOPED_READ -> when (toolId) {
                "browser_use" -> action in NexoToolEffectClassifier.BROWSER_READ_ONLY_ACTIONS &&
                    action !in BROWSER_NEVER_READ_ONLY_ACTIONS
                "nexo_control" -> action in NEXO_CONTROL_READ_ACTIONS ||
                    (action == "execute" && NexoAppControlRegistry.isSafeReadOnly(arguments.optString("id").trim()))
                "plugin" -> action in Plugin2AgentTool.READ_ONLY_ACTIONS
                "automation_manage" -> action in AUTOMATION_READ_ACTIONS
                "terminal_job" -> action in setOf("list", "read", "wait")
                "terminal_daemon" -> action in setOf("list", "logs")
                "subagent_profile" -> action in SUBAGENT_PROFILE_READ_ACTIONS
                "cloud_document" -> action in CLOUD_DOCUMENT_READ_ACTIONS
                "cloud_media" -> action in CLOUD_MEDIA_READ_ACTIONS
                "connector_call" -> action == "probe"
                "skills_inspect_github" -> !arguments.optBoolean("prepare_plugin", false)
                else -> false
            }
            ReadOnlySupport.WRITE_ONLY -> false
        }
    }

    fun resolveEffectiveClass(
        toolId: String,
        arguments: JSONObject,
        descriptor: ToolDescriptor? = null,
        allowFixedTerminalRead: Boolean = false,
    ): EffectClass {
        if (toolId in WORKFLOW_TOOLS) {
            val action = arguments.optString("action").trim().lowercase()
            return if (action in WORKFLOW_READ_ACTIONS) EffectClass.READ else EffectClass.REVERSIBLE_WRITE
        }
        if (toolId == "subagent") {
            return descriptor?.effectClass ?: EffectClass.REVERSIBLE_WRITE
        }
        if (isProvenReadOnlyCall(toolId, arguments, descriptor, allowFixedTerminalRead)) {
            return EffectClass.READ
        }
        return descriptor?.effectClass ?: NexoToolEffectClassifier.classify(toolId)
    }

    fun isBrowserSensitiveRead(toolId: String, arguments: JSONObject): Boolean =
        toolId == "browser_use" && arguments.optString("action").trim().lowercase() in BROWSER_SENSITIVE_READ_ACTIONS
}
