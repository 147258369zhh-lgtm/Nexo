package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
import java.util.UUID

/** 用完整增量 transcript 构造已完成 run 的后续用户回合。 */
internal object AgentContinuationBuilder {
    fun build(
        request: AgentRuntimeWire.RunRequest,
        response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text,
        supplement: String,
        newRunId: String = "run-${UUID.randomUUID()}",
        createdAt: Long = System.currentTimeMillis(),
    ): AgentRuntimeWire.RunRequest {
        require(request.operation == AgentRuntimeWire.OP_CHAT) { "该运行不是可继续的对话回合" }
        val uiPayload = request.handoff?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload) }
        val onDeviceOnly = RunProcessingConstraint.fromRequest(request) || RunProcessingConstraint.fromUserText(supplement)
        val baseHistory = response.contextSnapshot?.messages ?: (request.history +
            AgentConversationCodec.durableUserMessage(request.prompt, request.images).copy(
                messageId = uiPayload?.promptMessageId(request.runId) ?: "user-${request.runId}",
                sourcePluginIds = uiPayload?.let {
                    it.sourcePluginIds + it.promptSupplement?.sourcePluginIds.orEmpty()
                }.orEmpty(),
                sourcePluginRequestIds = uiPayload?.promptSourcePluginRequestIds.orEmpty(),
            ) +
            response.transcript)
        val handoff = request.handoff?.let { original ->
            if (original.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
                return@let original.copy(id = newRunId)
            }
            val payload = AgentUiHandoffPayload.from(original.payload)
            val nextSupplement = AgentUiHandoffPayload.Supplement(
                index = (payload.supplements.maxOfOrNull { it.index } ?: 0) + 1,
                text = supplement,
                createdAt = createdAt,
            )
            original.copy(
                id = newRunId,
                payload = AgentUiHandoffPayload(
                    conversationId = payload.conversationId,
                    workflowMode = payload.workflowMode,
                    selectedSkillIds = payload.selectedSkillIds,
                    promptSupplement = nextSupplement,
                    onDeviceOnly = onDeviceOnly,
                ).toJson(),
            )
        }
        return request.copy(
            runId = newRunId,
            onDeviceOnly = onDeviceOnly,
            operation = AgentRuntimeWire.OP_CHAT,
            rewriteTargetMessageId = null,
            modelSessionId = request.effectiveModelSessionId,
            prompt = supplement,
            images = emptyList(),
            history = baseHistory,
            handoff = handoff,
        )
    }

}
