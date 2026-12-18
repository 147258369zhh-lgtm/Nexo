package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import org.json.JSONObject

/** Builds non-user control messages injected by the model run loop. */
object ModelRunControlMessageBuilder {
    data class SteeringInput(
        val text: String,
        val sourcePluginIds: Set<String> = emptySet(),
        val sourcePluginRequestIds: Set<String> = emptySet(),
    )

    fun workflowInstruction(instruction: String): JSONObject =
        JSONObject()
            .put("role", "user")
            .put("content", "[Nexo 运行器提示，不是用户消息] $instruction")
            .put(PROMPT_INJECTION_MARKER, true)

    fun steeringMessage(operationId: String, index: Int, input: SteeringInput): JSONObject =
        AgentConversationCodec.userTextMessage(
            "用户补充指令：${input.text}\n\n请基于当前任务上下文继续执行，不要从头重复已经完成或已经验证过的操作。",
        ).put("_nexo_message_id", "user-$operationId-supplement-$index")
            .also {
                AgentConversationCodec.writePluginSources(it, input.sourcePluginIds, input.sourcePluginRequestIds)
            }
}
