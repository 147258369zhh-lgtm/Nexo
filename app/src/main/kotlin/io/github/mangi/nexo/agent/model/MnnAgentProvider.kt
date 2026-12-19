package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray

internal object MnnAgentProvider : LocalTextProvider<AgentRunController>(
    LocalEngineKind.MNN_TEXT, "MNN", "MNN 本地模型没有返回文本",
), SuspendingAgentProviderClient {
    override suspend fun infer(
        request: ProviderRequest,
        messages: JSONArray,
        runController: AgentRunController,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion {
        val config = request.effectiveConfig
        return MnnRuntimeManager.complete(
            recordId = config.model,
            systemPrompt = config.systemPrompt,
            messages = messages,
            runController = runController,
            runId = MnnIpcRequest.runId(request.sessionId, request.requestId),
            outputTokenCeiling = request.localOutputTokenCeiling(),
            onDelta = onDelta,
        )
    }
}
