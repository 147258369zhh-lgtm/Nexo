package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import io.github.mangi.nexo.agent.runtime.AgentEvent

internal data class AgentExtensionCompletion(val chunks: List<String>) {
    val text: String get() = chunks.joinToString("")
}

/** Application-owned extension hooks; provider adapters and the loop remain protocol owners. */
internal interface AgentRunExtensions : AutoCloseable {
    fun input(prompt: String, attachmentCount: Int = 0): String = prompt
    fun prepare(messages: JSONArray, systemCount: Int, tools: JSONArray): JSONArray = tools
    fun tools(tools: JSONArray): JSONArray = tools
    fun process(messages: JSONArray, systemCount: Int, maxTokens: Int?): AgentExtensionCompletion? = null
    fun processStreaming(messages: JSONArray, systemCount: Int, maxTokens: Int?, onDelta: (String) -> Unit): AgentExtensionCompletion? =
        process(messages, systemCount, maxTokens)
    fun event(event: AgentEvent) = Unit
    fun finished(success: Boolean) = Unit
    fun intercept(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult? = null
    fun completed(call: AgentToolProtocol.ToolCall, result: AgentToolProtocol.ToolResult) = Unit
    fun permissionChecked(call: AgentToolProtocol.ToolCall, allowed: Boolean) = Unit
    fun toolStarting(call: AgentToolProtocol.ToolCall) = Unit
    fun toolFailed(call: AgentToolProtocol.ToolCall) = Unit
    fun executeTool(call: AgentToolProtocol.ToolCall, execute: () -> AgentToolProtocol.ToolResult): AgentToolProtocol.ToolResult {
        val denied = intercept(call)
        if (denied != null) return denied
        val result = try { execute() } catch (failure: Throwable) {
            if (failure !is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
                try { toolFailed(call) } catch (_: Exception) { }
            }
            throw failure
        }
        try { completed(call, result) } catch (failure: Exception) {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("Package result hook failed after tool settled: ${failure.javaClass.simpleName}")
        }
        return result
    }

    suspend fun executeToolSuspend(
        call: AgentToolProtocol.ToolCall,
        execute: suspend () -> AgentToolProtocol.ToolResult,
    ): AgentToolProtocol.ToolResult {
        val denied = intercept(call)
        if (denied != null) return denied
        val result = try { execute() } catch (failure: Throwable) {
            if (failure !is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
                try { toolFailed(call) } catch (_: Exception) { }
            }
            throw failure
        }
        try { completed(call, result) } catch (failure: Exception) {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("Package result hook failed after tool settled: ${failure.javaClass.simpleName}")
        }
        return result
    }
    override fun close() = Unit
    companion object { val NONE = object : AgentRunExtensions {} }
}
