package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import org.json.JSONArray

internal object LlamaCppAgentProvider : LocalTextProvider<AgentRunController>(
    LocalEngineKind.GGUF_TEXT, "GGUF", "本地模型没有返回文本",
), SuspendingAgentProviderClient {
    override suspend fun infer(
        request: ProviderRequest,
        messages: JSONArray,
        runController: AgentRunController,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion {
        val config = request.effectiveConfig
        return LlamaCppRuntimeManager.complete(
            recordId = config.model,
            systemPrompt = config.systemPrompt,
            messages = messages,
            runController = runController,
            runId = GgufRequestJournal.runId(request.sessionId, request.requestId),
            outputTokenCeiling = request.localOutputTokenCeiling(),
            onDelta = onDelta,
        )
    }
}
