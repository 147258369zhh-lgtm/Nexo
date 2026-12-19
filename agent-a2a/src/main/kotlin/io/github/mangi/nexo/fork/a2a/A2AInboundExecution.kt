package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire

/** Narrow boundary between the HTTP protocol engine and the Agent runtime. */
interface A2AInboundTaskHandler {
    val persistentTasks: Boolean
    suspend fun recoverPendingTasks(): Int = 0
    suspend fun sendMessage(
        request: A2ASendMessageRequest,
        access: A2AToolAccess = A2AToolAccess.readOnly("direct-request"),
    ): A2ASendMessageResponse
    suspend fun getTask(taskId: String, historyLength: Int? = null): A2ATask
    suspend fun cancelTask(taskId: String): A2ATask
    suspend fun authorizeTask(taskId: String, peerId: String) {}
    fun close() = Unit
}

data class A2AInboundExecutionRequest(
    val taskId: String,
    val contextId: String,
    val prompt: String,
    val history: List<ConversationMessage>,
    val access: A2AToolAccess = A2AToolAccess.readOnly("default"),
    /** True when [prompt] is a follow-up turn rather than the task's original prompt. */
    val continuation: Boolean = false,
    val continuationCount: Int = 0,
    val localApproval: AgentRuntimeWire.A2ALocalApprovalGrant? = null,
    /** Local digests of calls that already settled before this owner approval. */
    val settledCalls: List<String> = emptyList(),
)

/** Outcome of one inbound turn; paused turns leave the task waiting on the remote peer. */
sealed interface A2AInboundExecutionOutcome {
    data class Completed(val answer: String) : A2AInboundExecutionOutcome
    data class InputRequired(val prompt: String) : A2AInboundExecutionOutcome
    data class AuthRequired(
        val reason: String,
        /** Local-only pause identity of the exact call waiting for the owner; never remote data. */
        val pause: AgentRuntimeWire.RunPause? = null,
    ) : A2AInboundExecutionOutcome
}

interface A2AInboundExecutor {
    suspend fun execute(request: A2AInboundExecutionRequest): String

    /**
     * Seam for executors that can pause a run. The default keeps the text-only contract used by
     * existing executors and treats their answer as a completed turn. The Runtime executor uses it
     * to leave the task in INPUT_REQUIRED/AUTH_REQUIRED instead of answering for the peer.
     */
    suspend fun executeOutcome(request: A2AInboundExecutionRequest): A2AInboundExecutionOutcome =
        A2AInboundExecutionOutcome.Completed(execute(request))

    fun cancel(taskId: String) = Unit
}

/** Keep the coordinator grant and runtime schema on one effective allowlist. */
fun runtimeAllowedTools(access: A2AToolAccess): Set<String> =
    access.allowedTools - A2AToolAccess.HIGH_RISK_TOOLS + A2AInboundRuntimeOutcome.INPUT_TOOL
