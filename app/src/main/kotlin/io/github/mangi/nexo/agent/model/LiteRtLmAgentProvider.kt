package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray

internal object LiteRtLmAgentProvider : LocalTextProvider<AgentRunController>(
    LocalEngineKind.LITERT_TEXT, "LITERTLM", "本地模型没有返回文本",
), SuspendingAgentProviderClient {
    override suspend fun infer(
        request: ProviderRequest,
        messages: JSONArray,
        runController: AgentRunController,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion {
        val config = request.effectiveConfig
        return LiteRtLmRuntimeManager.complete(
            recordId = config.model,
            systemPrompt = config.systemPrompt,
            messages = messages,
            runController = runController,
            requestId = LiteRtRunJournal.runId(request.sessionId, request.requestId),
            outputTokenCeiling = request.localOutputTokenCeiling(),
            allowSpeculativeText = LiteRtLmSpeculationPolicy.isConversationalTurnEligible(
                isChat = request.purpose == ProviderRequestPurpose.CHAT,
                messages = request.messages,
            ),
            onDelta = onDelta,
        )
    }
}
