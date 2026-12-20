package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import java.util.concurrent.atomic.AtomicInteger

/** One counter per child, shared by direct and nested calls. Recheck the workflow after approval. */
class SubagentToolGate(
    private val profile: SubagentProfile,
    private val limit: Int?,
    private val parentAllows: (String) -> Boolean,
    private val workflowAllows: (String, String) -> Boolean,
    private val authorize: suspend (AgentToolProtocol.ToolCall) -> AgentToolProtocol.ToolResult?,
    private val checked: (AgentToolProtocol.ToolCall, Boolean) -> Unit,
    private val rejected: (AgentToolProtocol.ToolCall) -> Unit,
    private val starting: (AgentToolProtocol.ToolCall) -> Unit,
    private val executor: AgentToolProtocol.ToolExecutor,
) : AgentToolProtocol.ToolExecutor {
    private val used = AtomicInteger()

    override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        val name = toolCall.name
        val denied = when {
            !profile.isToolAllowed(name) || !parentAllows(name) || !workflowAllows(name, toolCall.argumentsJson) ->
                errorResult("SUBAGENT_TOOL_FORBIDDEN", "当前 Subagent (${profile.name}) 不允许调用工具 $name")
            limit != null && used.incrementAndGet() > limit ->
                errorResult(
                    "SUBAGENT_TOOL_BUDGET_EXCEEDED",
                    "当前 Subagent (${profile.name}) 已达到 $limit 次工具调用预算；请基于已有结果完成汇报。",
                )
            else -> authorize(toolCall) ?: if (!workflowAllows(name, toolCall.argumentsJson)) {
                errorResult("SUBAGENT_TOOL_FORBIDDEN", "主任务已进入只读阶段，该操作未执行")
            } else null
        }
        checked(toolCall, denied == null)
        if (denied != null) {
            rejected(toolCall)
            return denied
        }
        starting(toolCall)
        return executor.execute(toolCall)
    }
}
