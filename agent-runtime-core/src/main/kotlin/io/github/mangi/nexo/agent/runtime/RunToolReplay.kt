package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONObject

/** Resolve recovery restrictions against the current continuation, including after MCP resume. */
class RunToolReplay(
    private val mode: RunMode,
    private val safeInputReplay: Boolean,
    private val currentInput: () -> RecoveredRunInputStore.Prepared?,
    private val descriptorEffect: (String, JSONObject) -> EffectClass?,
    private val classify: (String) -> EffectClass,
    private val digest: (String) -> String,
) {
    fun denial(
        call: AgentToolProtocol.ToolCall,
        arguments: JSONObject,
        controller: RunLifecycle,
    ): AgentToolProtocol.ToolResult? {
        val recoveredInput = currentInput()
        if ((recoveredInput?.uncertainTools?.isNotEmpty() == true ||
                (recoveredInput != null && !safeInputReplay && mode !in setOf(RunMode.CHAT, RunMode.SIMPLE))) &&
            call.name != "request_user_input" &&
            descriptorEffect(call.name, arguments) != EffectClass.READ
        ) return AgentToolProtocol.ToolResult(
            JSONObject().put("ok", false).put("code", "RECOVERY_EFFECT_VERIFICATION_REQUIRED")
                .put("message", "中断批次含执行状态未知的操作，本次恢复仅核对资料和整理答复；需用户检查后另行明确下达操作，未重放副作用").toString(),
        )
        val effect = descriptorEffect(call.name, arguments) ?: classify(call.name)
        recoveredInput?.settledReplayDenial(call, effect)?.let { return it }
        if (controller.isSettledA2ACall(call.name, effect, digest(call.argumentsJson))) {
            return AgentToolProtocol.ToolResult(
                JSONObject().put("ok", false).put("code", "A2A_ALREADY_SETTLED").put("status", "already_settled")
                    .put("message", "该调用在本机审批前已经执行；为避免重复副作用，本次未再次执行。").toString(),
            )
        }
        return null
    }

    fun recordSettled(call: AgentToolProtocol.ToolCall, runController: RunLifecycle) {
        if (!runController.isRemoteA2AInbound) return
        val args = runCatching { JSONObject(call.argumentsJson.ifBlank { "{}" }) }.getOrNull()
        val effect = args?.let { descriptorEffect(call.name, it) } ?: classify(call.name)
        runController.recordSettledA2AToolCall(call.name, effect, digest(call.argumentsJson))
    }
}
