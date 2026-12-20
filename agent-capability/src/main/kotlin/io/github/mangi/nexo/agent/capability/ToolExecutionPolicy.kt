package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.control.NexoControlException
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.model.AgentToolArgumentSanitizer
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONObject

/** External descriptors cannot override a registered local effect or the workflow read boundary. */
class ToolExecutionPolicy(val effects: ToolEffectResolver) {
    class Resolution internal constructor(
        val local: ToolDescriptor,
        val published: ToolDescriptor,
        val effective: ToolDescriptor,
        val provenReadOnly: Boolean,
    )

    fun resolve(
        directory: CapabilityDirectory,
        toolName: String,
        arguments: JSONObject,
        toolDescriptor: ToolDescriptor?,
    ): Resolution {
        val nativeDescriptor = directory.describe(toolName)
        val local = nativeDescriptor ?: externalDescriptor(toolName)
        val authoritativeDescriptor = nativeDescriptor ?: toolDescriptor ?: local
        val provenReadOnly = effects.isProvenReadOnlyCall(
            toolId = toolName,
            arguments = arguments,
            descriptor = authoritativeDescriptor,
            allowFixedTerminalRead = true,
        )
        val localDescriptor = if (provenReadOnly) local.copy(effectClass = EffectClass.READ) else local
        val descriptor = toolDescriptor ?: localDescriptor
        require(descriptor.id == toolName) { "TOOL_DESCRIPTOR_MISMATCH" }
        val effectiveDescriptor = when {
            provenReadOnly -> descriptor.copy(effectClass = EffectClass.READ)
            nativeDescriptor != null -> descriptor.copy(effectClass = localDescriptor.effectClass)
            else -> descriptor
        }
        return Resolution(localDescriptor, descriptor, effectiveDescriptor, provenReadOnly)
    }

    fun invalidArguments(
        toolName: String,
        arguments: JSONObject,
        schema: JSONObject,
    ): CapabilityAuthorization.Denied? {
        try {
            val cleaned = JSONObject(arguments.toString())
            AgentToolArgumentSanitizer.stripNullFields(cleaned)
            NexoControlSchema.validate(schema, cleaned)
        } catch (invalid: NexoControlException) {
            return CapabilityAuthorization.Denied("INVALID_TOOL_ARGUMENT", invalid.message)
        }
        AgentTerminalToolCatalog.missingActionParameter(toolName, arguments)?.let { field ->
            return CapabilityAuthorization.Denied("INVALID_TOOL_ARGUMENT", "当前终端动作需要非空参数 $field。")
        }
        return null
    }

    private fun externalDescriptor(toolName: String): ToolDescriptor {
        val effect = NexoToolEffectClassifier.classify(toolName)
        val namespace = when {
            toolName in MailCapabilityBusAdapter.TOOL_NAMES -> MailCapabilityBusAdapter.NAMESPACE
            toolName in CloudDriveCapabilityBusAdapter.TOOL_NAMES -> CloudDriveCapabilityBusAdapter.NAMESPACE
            else -> toolName.substringBefore('_', "external")
        }
        val hostKind = when {
            toolName.startsWith("mcp_") -> HostKind.MCP
            toolName.startsWith("plugin__") -> HostKind.PLUGIN
            toolName.startsWith("a2a_") -> HostKind.A2A
            toolName in MailCapabilityBusAdapter.TOOL_NAMES ||
                toolName in CloudDriveCapabilityBusAdapter.TOOL_NAMES -> HostKind.CONNECTOR
            else -> HostKind.NATIVE_ANDROID
        }
        return ToolDescriptor(
            id = toolName,
            namespace = namespace,
            shortDescription = "外部能力 $toolName",
            modelDescription = "外部能力 $toolName",
            inputSchemaRef = "nexo-tool://$toolName/input",
            effectClass = effect,
            replayPolicy = NexoToolEffectClassifier.replayPolicy(effect),
            timeoutMs = 120_000,
            hostKind = hostKind,
        )
    }

    fun planModeAllows(
        mode: RunMode?,
        toolName: String,
        localDescriptor: ToolDescriptor?,
        arguments: JSONObject? = null,
    ): Boolean {
        if (mode != RunMode.PLAN) return true
        val args = arguments ?: JSONObject()
        if (effects.isProvenReadOnlyCall(toolName, args, localDescriptor, allowFixedTerminalRead = false)) {
            return true
        }
        if (toolName !in PLAN_MODE_CONTROL_TOOLS) return false
        val action = args.optString("action", "status").trim().lowercase()
        return when (toolName) {
            "plan_manage" -> action in setOf("", "status", "revision", "set", "replace")
            "goal_manage" -> action in setOf("", "status", "revision")
            "notepad_manage" -> action in setOf("", "read", "revision")
            else -> false
        }
    }

    fun workflowTerminalAllows(
        toolName: String,
        arguments: JSONObject,
        localDescriptor: ToolDescriptor,
        effectiveDescriptor: ToolDescriptor,
    ): Boolean {
        if (localDescriptor.effectClass == EffectClass.READ &&
            effectiveDescriptor.effectClass == EffectClass.READ
        ) return true
        if (toolName !in PLAN_MODE_CONTROL_TOOLS) return false
        val action = arguments.optString("action").trim().lowercase()
        return action.isEmpty() || action in TERMINAL_READ_ACTIONS
    }

    fun workflowPausedAllows(
        toolName: String,
        arguments: JSONObject,
        localDescriptor: ToolDescriptor,
        effectiveDescriptor: ToolDescriptor,
    ): Boolean {
        if (localDescriptor.effectClass == EffectClass.READ &&
            effectiveDescriptor.effectClass == EffectClass.READ
        ) return true
        if (toolName !in PLAN_MODE_CONTROL_TOOLS) return false
        val action = arguments.optString("action").trim().lowercase()
        return when (toolName) {
            "goal_manage" -> when (action) {
                "status", "revision", "revise", "pause", "cancel", "increase_budget" -> true
                "transition" -> arguments.optString("transition").trim().lowercase() in setOf("resume", "fail", "cancel")
                else -> false
            }
            "plan_manage" -> action in setOf("status", "revision", "replace", "adopt")
            "notepad_manage" -> action in setOf("read", "revision")
            else -> false
        }
    }

    private val PLAN_MODE_CONTROL_TOOLS = setOf("goal_manage", "plan_manage", "notepad_manage")
    private val TERMINAL_READ_ACTIONS = setOf("status", "read", "revision")
}
