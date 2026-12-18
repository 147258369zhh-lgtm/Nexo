package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.content.Context
import io.github.mangi.nexo.agent.mcp.McpContinuationRecovery
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentToolBatchRecovery
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Resumes an interrupted MCP continuation tool call inside the coroutine-native runtime.
 */
internal object RunMcpContinuationResumer {

    suspend fun resumeIfNeeded(
        appContext: Context,
        config: ModelConfig,
        env: PreparedRunEnvironment,
        runController: AgentRunController,
        runBudgetGuard: AgentRunBudgetGuard,
        authorizeToolCall: suspend (AgentToolProtocol.ToolCall, AgentRunController) -> AgentToolProtocol.ToolResult?,
        onEvent: (AgentEvent) -> Unit,
    ) {
        val recovery = env.recoveredInput?.takeIf { it.mcpContinuationId != null } ?: return
        check(env.canonicalRun.mode in setOf(RunMode.CHAT, RunMode.SIMPLE) || env.safeInputReplay) {
            "WORKFLOW_CONTEXT_UNVERIFIED_FOR_MCP_RECOVERY"
        }
        val continuationId = requireNotNull(recovery.mcpContinuationId)
        val origin = recovery.mcpOriginRunId ?: recovery.originalRunId
        val originalCall = McpContinuationRecovery.recoveryCall(
            appContext,
            continuationId,
            origin,
            recovery.toolCallId,
            runController.dataBoundary,
            allowSensitiveResume = runController.isLocalFullAccess,
        )
        check(originalCall.id == recovery.toolCallId && originalCall.name == recovery.toolName) {
            "MCP续传工具归属不匹配"
        }
        val blocked = authorizeToolCall(originalCall, runController)
        check(blocked == null) { "MCP续传未获得当前工具授权，未发送续传请求；已保存用户回答" }
        runBudgetGuard.beforeToolCall()
        onEvent(AgentEvent.ToolStarted(1, originalCall.id, originalCall.name, "从已保存的MCP请求状态续传"))
        val actual = RuntimeInvocationScope.withControllerSuspend(runController) {
            RuntimeInvocationScope.withToolInvocationSuspend(
                RuntimeInvocationScope.ToolInvocation(
                    originalCall.id,
                    originalCall.name,
                    config.providerId,
                    config.model,
                    AgentConversationCodec.encodeTranscriptForStorage(recovery.messages),
                ),
            ) {
                val resumed = withContext(Dispatchers.IO) {
                    McpContinuationRecovery.resume(
                        appContext,
                        continuationId,
                        origin,
                        recovery.toolCallId,
                        requireNotNull(recovery.mcpInputRequestId),
                        recovery.mcpInputPage,
                        recovery.answerResult,
                    )
                }
                RunArtifactCapture.externalResult(
                    appContext,
                    originalCall,
                    resumed,
                    when {
                        env.meetingId != null -> "meeting"
                        env.conversationId != null -> "conversation"
                        env.taskId != null -> "task"
                        else -> null
                    },
                    env.meetingId ?: env.conversationId ?: env.taskId,
                )
            }
        }
        val dataBoundary = runController.dataBoundary
        dataBoundary.recordResult(originalCall.name, actual)
        val receipt = ConversationMessage(
            "tool",
            actual.content,
            toolCallId = recovery.toolCallId,
            dataOrigins = dataBoundary.originNames(),
        )
        var continued = AgentToolBatchRecovery.completeInterrupted(recovery.messages + receipt, NexoToolDescriptors::replayVerdict)
        if (actual.images.isNotEmpty() && config.supportsImageInput) {
            continued = continued + AgentConversationCodec.fromJsonObject(
                AgentConversationCodec.userMessage("MCP续传返回的真实工具观察图片", actual.images),
            )
        }
        env.recoveredInput = recovery.copy(messages = continued, mcpContinuationId = null)
        onEvent(
            AgentEvent.ToolFinished(
                1,
                originalCall.id,
                originalCall.name,
                "MCP续传已返回真实工具结果",
                actual.images.size,
                actual.images.sumOf { it.bytes },
                success = runCatching { JSONObject(actual.content).optBoolean("ok", true) }.getOrDefault(true),
                artifacts = actual.artifacts,
            ),
        )
    }
}
