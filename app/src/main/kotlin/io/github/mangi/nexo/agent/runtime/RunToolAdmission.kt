package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.model.AgentToolProtocol.ToolCall
import io.github.mangi.nexo.agent.model.AgentToolProtocol.ToolResult
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.run.ToolResourceGate
import io.github.zhh_lgtm.nexo.run.ToolResourceBusy
import org.json.JSONException
import org.json.JSONObject

/** Shared by the parent, delegated calls and child runs, after policy authorization. */
internal object RunToolAdmission {
    suspend fun execute(
        call: ToolCall,
        owner: AgentRunController,
        onResourceBusy: suspend () -> Unit = {},
        dispatch: suspend () -> ToolResult,
    ): ToolResult {
        owner.throwIfCancelled()
        val args = try {
            JSONObject(call.argumentsJson.ifBlank { "{}" })
        } catch (_: JSONException) {
            return error("TOOL_ARGUMENTS_INVALID", "请按工具目录提供参数对象。")
        }
        // A coordinator must not hold a device or IO lease while waiting for a child or the user.
        if (call.name == "subagent" || call.name == "request_user_input") return dispatch()
        val local = NexoToolDescriptors.describe(call.name)
        val read = local != null && NexoToolDescriptors.effects.resolveEffectiveClass(
            call.name, args, local, allowFixedTerminalRead = true,
        ) == EffectClass.READ
        val resource = local?.concurrencyKey ?: resource(call.name, local != null)
        return try {
            ToolResourceGate.shared.withResource(resource, read) {
                owner.throwIfCancelled()
                val result = dispatch()
                owner.throwIfCancelled()
                normalizeFailure(result)
            }
        } catch (busy: ToolResourceBusy) {
            if (read) onResourceBusy()
            error("TOOL_RESOURCE_BUSY", requireNotNull(busy.message))
        }
    }

    private fun normalizeFailure(result: ToolResult): ToolResult {
        if (!result.content.trimStart().startsWith('{')) return result
        val json = try { JSONObject(result.content) } catch (_: JSONException) { return result }
        if (json.optBoolean("ok", true) || json.optString("code").isNotBlank()) return result
        json.put("code", if (json.optBoolean("outcome_unknown")) "ACTION_OUTCOME_UNKNOWN" else "TOOL_FAILED")
        if (json.optString("message").isBlank()) {
            json.put("message", json.optString("error").ifBlank { "工具未完成，请核对参数与目标状态后再决定下一步。" })
        }
        return result.copy(content = json.toString())
    }

    private fun error(code: String, message: String) =
        ToolResult(JSONObject().put("ok", false).put("code", code).put("message", message).toString())

    internal fun resource(name: String, native: Boolean): String = when {
        !native -> "extension"
        name.startsWith("memory_") || name.startsWith("character_memory_") || name.startsWith("knowledge_") -> "memory"
        name.startsWith("skills_") -> "skills"
        name.startsWith("schedule_") -> "schedule"
        name == "set_clipboard" -> "device.clipboard"
        name == "set_setting" -> "device.settings"
        name.startsWith("browser_") -> "browser"
        name == "plan_manage" || name == "goal_manage" -> "workflow"
        name == "subagent_profile" -> "profiles"
        name.contains("file") || name.contains("directory") || name.contains("workspace") ||
            name in setOf("apply_patch", "exec_command", "write_stdin", "shell", "terminal", "terminal_job", "terminal_daemon", "linux") -> "filesystem"
        else -> "device.snapshot"
    }
}
