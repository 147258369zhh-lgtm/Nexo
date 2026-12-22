package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Per-run, per-tool failure circuit. Only dispatch-approved reads and subagents may overlap. */
internal class ToolFailureCircuit {
    private class Circuit {
        val serial = Mutex()
        @Volatile var failures = 0
            private set

        @Synchronized fun record(failed: Boolean) {
            // A late success from an already running peer cannot reopen the circuit.
            if (failures < 3) failures = if (failed) failures + 1 else 0
        }
    }

    private val circuits = mutableMapOf<String, Circuit>()

    suspend fun execute(
        name: String,
        parallel: Boolean = false,
        invoke: suspend () -> AgentToolProtocol.ToolResult,
    ): AgentToolProtocol.ToolResult {
        val circuit = synchronized(circuits) { circuits.getOrPut(name) { Circuit() } }
        return if (parallel) circuit.dispatch(invoke) else circuit.serial.withLock { circuit.dispatch(invoke) }
    }

    private suspend fun Circuit.dispatch(invoke: suspend () -> AgentToolProtocol.ToolResult): AgentToolProtocol.ToolResult {
        if (failures >= 3) {
            return AgentToolProtocol.ToolResult(
                JSONObject().put("ok", false).put("code", "TOOL_FAILURE_CIRCUIT_OPEN")
                    .put("status", "not_executed").put("retryable", false)
                    .put("message", "该工具连续失败 3 次，本次运行已停止重试。请使用其他工具或降级方案，并向用户说明失败原因。")
                    .toString(),
            )
        }
        val result = try {
            invoke()
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is InterruptedException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal ||
                failure is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
            ) throw failure
            record(true)
            throw failure
        }
        val json = runCatching { JSONObject(result.content) }.getOrNull()
        if (json?.optString("status") != "not_executed") {
            record(json?.has("ok") == true && !json.optBoolean("ok", true))
        }
        return result
    }
}
