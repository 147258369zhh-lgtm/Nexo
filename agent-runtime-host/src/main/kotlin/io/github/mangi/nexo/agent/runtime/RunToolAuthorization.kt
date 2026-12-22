package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.deferredForSteering
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import org.json.JSONObject

/** Shared execution-side checks for parent, child, plugin and resumed MCP calls. */
class RunToolAuthorization(
    private val access: RunToolAccess,
    private val replay: RunToolReplay,
    private val approvalSession: RunApprovalSession,
    private val memoryToolAvailable: (String) -> Boolean,
    private val blockedSkill: (String) -> AgentToolProtocol.ToolResult?,
    private val hostAvailable: (String, JSONObject?) -> Boolean,
    private val selfScopedTool: (String, AgentRunController) -> Boolean = { _, _ -> false },
    private val authorizeExecution: suspend (AgentToolProtocol.ToolCall, JSONObject, AgentRunController) -> CapabilityAuthorization,
) {
    suspend fun authorizeToolCall(
        call: AgentToolProtocol.ToolCall,
        controller: AgentRunController,
    ): AgentToolProtocol.ToolResult? {
        controller.throwIfCancelled()
        if (access.simpleChatMode) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "SIMPLE_MODE_TOOLS_DISABLED")
                .put("message", "当前处于简单模式（纯聊天），不允许调用任何工具").toString(),
        )
        if (controller.instructionsPending) return deferredForSteering(call)
        if (controller.approvalPolicy == null) controller.bindApprovalPolicy(access.approvalPolicy, session = approvalSession)
        if (!access.groupEnabled(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_GROUP_DISABLED")
                .put("message", "当前运行未启用该工具组，请先核对工具开关").toString(),
        )
        if (call.name == "skills_read") {
            val identifier = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }).optString("skillId") }.getOrDefault("")
            blockedSkill(identifier)?.let { return it }
        }
        if (!memoryToolAvailable(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "MEMORY_SCOPE_UNAVAILABLE").put("message", "当前运行没有可用的记忆权限").toString(),
            sensitive = true,
        )
        if (!access.currentRunToolPolicy(controller).isAllowed(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY").put("message", "工具不在本次运行权限范围内").toString(),
        )
        if (!hostAvailable(call.name, null)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "HOST_TOOL_UNAVAILABLE").put("message", "该外部工具已停用或连接配置已变化").toString(),
        )
        val arguments = if (call.invalidArgumentShape) null else runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        if (arguments == null) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "INVALID_TOOL_ARGUMENT").put("argument_error", "not_object")
                .put("message", "工具参数必须是完整的 JSON object，请按该工具的定义重新生成参数。").toString(),
        )
        replay.denial(call, arguments, controller)?.let { return it }
        if (!hostAvailable(call.name, arguments)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "HOST_TOOL_UNAVAILABLE")
                .put("message", "所选 Linux 环境未就绪、权限已变化或连接不可用，本次未执行").toString(),
        )
        val authorization = authorizeExecution(call, arguments, controller)
        if (authorization is CapabilityAuthorization.Denied) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", authorization.code).put("message", authorization.reason).toString(),
        )
        controller.throwIfCancelled()
        if (controller.instructionsPending) return deferredForSteering(call)
        if (!selfScopedTool(call.name, controller) && !access.selectedSkillPolicy.isAllowed(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "SKILL_POLICY_REVOKED").toString(),
        )
        if (!access.modelToolAvailable(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_OFFERED")
                .put("message", "等待期间工具或权限已变化，本次未执行").toString(),
        )
        if (!access.currentRunToolPolicy(controller).isAllowed(call.name)) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY").toString(),
        )
        access.authorized(call, controller)
        return null
    }
}
