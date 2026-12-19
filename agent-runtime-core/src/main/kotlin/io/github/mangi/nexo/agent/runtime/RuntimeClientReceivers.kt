package io.github.mangi.nexo.agent.runtime

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.run.AgentRunAttachDelivery

internal class RuntimeClientHandler(
    private val onEvent: (AgentEvent) -> Unit,
    private val onResult: (Bundle) -> Unit,
    private val onRequestIngested: () -> Unit,
) : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        when (msg.what) {
            AgentRuntimeWire.MSG_EVENT -> {
                val data = msg.data ?: return
                try { AgentRuntimeWire.eventFromBundle(data)?.let(onEvent) }
                catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_event_projection_failed") {
                        "Runtime event projection failed: type=${failure.safeLogType()}"
                    }
                } finally {
                    AgentRuntimeWire.closeImageDescriptors(data)
                }
            }
            AgentRuntimeWire.MSG_RESULT -> onResult(msg.data ?: return)
            AgentRuntimeWire.MSG_REQUEST_INGESTED -> {
                AgentRuntimeWire.closeImageDescriptors(msg.data)
                onRequestIngested()
            }
            else -> AgentRuntimeWire.closeImageDescriptors(msg.data)
        }
    }
}

internal class RuntimeDrainHandler(private val onResults: (Bundle) -> Unit) :
    Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        if (msg.what == AgentRuntimeWire.MSG_DRAIN_RESULTS_RESPONSE) {
            onResults(msg.data ?: return)
        } else {
            AgentRuntimeWire.closeImageDescriptors(msg.data)
        }
    }
}

/** Control replies never transfer their payload to a background consumer. */
internal class RuntimeControlHandler(
    private val expected: Int,
    private val onResponse: (Bundle) -> Unit,
) : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        val data = msg.data
        try {
            if (msg.what == expected) onResponse(data)
        } catch (failure: Exception) {
            AndroidAgentLogger.warnThrottled("runtime_invalid_control_reply") {
                "Runtime control reply unavailable: type=${failure.safeLogType()}"
            }
        } finally {
            AgentRuntimeWire.closeImageDescriptors(data)
        }
    }
}

internal class RuntimeActiveRunHandler(
    private val onResponse: (AgentRuntimeClient.ActiveRunQuery) -> Unit,
) : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        val data = msg.data
        try {
            if (msg.what != AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE) return
            val id = try {
                AgentRuntimeWire.activeRunId(data)
            } catch (failure: Exception) {
                AndroidAgentLogger.warnThrottled("runtime_active_run_invalid") {
                    "Runtime active run unavailable: type=${failure.safeLogType()}"
                }
                null
            }
            onResponse(if (id == null) AgentRuntimeClient.ActiveRunQuery.Unavailable
                else AgentRuntimeClient.ActiveRunQuery.Known(id.takeIf(String::isNotEmpty)))
        } finally {
            AgentRuntimeWire.closeImageDescriptors(data)
        }
    }
}

internal class RuntimeAttachHandler(
    private val runId: String,
    onReplay: ((List<AgentEvent>) -> Unit)?,
    onEvent: (AgentEvent) -> Unit,
    onAttachResponse: (Boolean) -> Unit,
    private val onResult: (Bundle) -> Unit,
) : Handler(Looper.getMainLooper()) {
    private val delivery = AgentRunAttachDelivery<AgentEvent, AgentRuntimeWire.RunResult>(
        onReplay = onReplay, onEvent = onEvent, onAttachResponse = onAttachResponse, onResult = {},
        onProjectionFailure = { failure ->
            AndroidAgentLogger.warnThrottled("runtime_event_projection_failed") {
                "Runtime event projection failed: type=${failure.safeLogType()}"
            }
        },
    )

    override fun handleMessage(msg: Message) {
        when (msg.what) {
            AgentRuntimeWire.MSG_EVENT -> {
                val data = msg.data ?: return
                try {
                    AgentRuntimeWire.eventFromBundle(data)?.let(delivery::event)
                } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_attach_event_decode_failed") {
                        "Runtime attach event decode failed: type=${failure.safeLogType()}"
                    }
                } finally {
                    AgentRuntimeWire.closeImageDescriptors(data)
                }
            }
            AgentRuntimeWire.MSG_RESULT -> {
                val data = msg.data ?: return
                var accepted = false
                try {
                    if (AgentRuntimeWire.runIdFromBundle(data) == runId && delivery.beginResult()) {
                        onResult(data)
                        accepted = true
                    }
                } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_attach_result_failed") {
                        "Runtime attach result rejected: type=${failure.safeLogType()}"
                    }
                } finally {
                    if (!accepted) AgentRuntimeWire.closeImageDescriptors(data)
                }
            }
            AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE -> {
                val data = msg.data ?: return
                try {
                    if (AgentRuntimeWire.runIdFromBundle(data) == runId) {
                        delivery.attachResponse(AgentRuntimeWire.attachRunSucceeded(data))
                    }
                } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_attach_response_decode_failed") {
                        "Runtime attach response decode failed: type=${failure.safeLogType()}"
                    }
                } finally {
                    AgentRuntimeWire.closeImageDescriptors(data)
                }
            }
            else -> AgentRuntimeWire.closeImageDescriptors(msg.data)
        }
    }
}

internal class RuntimeActiveRunsHandler(
    private val onResponse: (AgentRuntimeClient.ActiveRunsQuery) -> Unit,
) : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) {
        val data = msg.data
        try {
            if (msg.what != AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE) return
            val runs = try {
                AgentRuntimeWire.completeActiveRuns(data)
            } catch (failure: Exception) {
                AndroidAgentLogger.warnThrottled("runtime_active_runs_invalid") {
                    "Runtime active runs unavailable: type=${failure.safeLogType()}"
                }
                null
            }
            onResponse(if (runs == null) AgentRuntimeClient.ActiveRunsQuery.Unavailable
                else AgentRuntimeClient.ActiveRunsQuery.Known(runs))
        } finally {
            AgentRuntimeWire.closeImageDescriptors(data)
        }
    }
}
