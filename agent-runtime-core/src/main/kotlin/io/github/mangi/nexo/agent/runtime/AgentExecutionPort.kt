package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger

/**
 * Single entry point for foreground Agent execution. Conversation and meeting callers may
 * shape requests differently, but model, tools, memory, skills and compaction execute through
 * the same cross-process runtime.
 */
object AgentExecutionPort {
    suspend fun runSuspend(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
        controller: RunLifecycle? = null,
    ): AgentRuntimeWire.RunResult =
        AgentRuntimeClient(context.applicationContext, AndroidAgentLogger).runSuspend(request, onEvent, controller)

    fun run(
        context: Context,
        request: AgentRuntimeWire.RunRequest,
        onEvent: (AgentEvent) -> Unit,
        controller: RunLifecycle? = null,
    ): AgentRuntimeWire.RunResult =
        AgentRuntimeClient(context.applicationContext, AndroidAgentLogger).run(request, onEvent, controller)
}
