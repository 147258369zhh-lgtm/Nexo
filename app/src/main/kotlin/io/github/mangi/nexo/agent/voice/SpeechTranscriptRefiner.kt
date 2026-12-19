package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.mangi.nexo.agent.runtime.RuntimeModelTasks
import io.github.mangi.nexo.agent.runtime.RuntimeModelTaskKind
import io.github.mangi.nexo.data.model.ModelRolePurpose
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal fun SpeechTranscriptRefiner(
    context: android.content.Context? = null,
    loadConfig: suspend () -> ModelConfig? = {
        RuntimeConfigRepository.currentRuntimeConfig()?.let { primary ->
            RuntimeConfigRepository.modelRoleRuntimeConfig(ModelRolePurpose.TRANSCRIPT, primary)
        }
    },
    runTask: (AgentRuntimeWire.RunRequest, AgentRunController) -> AgentRuntimeWire.RunResult = { request, controller ->
        RuntimeModelTasks.run(requireNotNull(context?.applicationContext ?: AgentAppContext.resolve()) { "APP_CONTEXT_UNAVAILABLE" }, request, controller)
    },
): SpeechTranscriptRefiner = SpeechTranscriptRefiner(loadConfig) { config, input ->
    coroutineScope {
        val controller = AgentRunController()
        val request = RuntimeModelTasks.request(RuntimeModelTaskKind.TRANSCRIPT, config, SpeechTranscriptRefiner.SYSTEM_PROMPT, input, "speech-input")
        // Provider 调用阻塞在 HTTP 上，不响应协程取消；等待方被取消或超时时由这里取消底层调用。
        val work = async(Dispatchers.IO) {
            val response = runTask(request, controller)
            if (!response.ok) {
                throw SpeechFailure(SpeechErrorCode.PROTOCOL, "纠错模型未完整返回")
            }
            response.content.trim()
        }
        try {
            work.await()
        } finally {
            controller.cancel()
        }
    }
}
