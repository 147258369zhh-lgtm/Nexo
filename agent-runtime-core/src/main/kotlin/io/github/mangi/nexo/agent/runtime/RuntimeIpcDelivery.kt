package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

/** Transmits already authorized results. The service owns caller identity, filtering and storage. */
open class RuntimeIpcDelivery(private val context: Context) {
    private val resultIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-result-io") }
    private val resultDispatcher = resultIo.asCoroutineDispatcher()
    private val resultScope = CoroutineScope(SupervisorJob() + resultDispatcher)

    fun shutdown() {
        resultIo.shutdown()
    }

    fun dispatchResultIoSuspend(block: suspend () -> Unit): kotlinx.coroutines.Job =
        resultScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                warn("runtime_result_io_failed", failure)
            }
        }

    fun sendEventTo(target: Messenger?, event: AgentEvent) {
        deliver(target, AgentRuntimeWire.MSG_EVENT, "runtime_event_delivery_failed") {
            AgentRuntimeWire.eventToBundle(event, context.cacheDir)
        }
    }

    fun sendResultTo(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        if (target == null) return
        try {
            resultIo.execute { sendResultNow(target, result) }
        } catch (_: RejectedExecutionException) {
            sendResultNow(target, result)
        }
    }

    fun sendResultNow(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        if (target == null) return
        val sent = deliver(target, AgentRuntimeWire.MSG_RESULT, "runtime_result_delivery_failed") {
            AgentRuntimeWire.toBundle(result, context.cacheDir)
        }
        if (sent) return
        val fallback = AgentRuntimeWire.RunResult(
            result.runId,
            false,
            "",
            "完整结果传输失败，已保存的历史未删除。请重新打开会话恢复。",
            contextSnapshotRef = result.runId,
            operation = result.operation,
        )
        deliver(target, AgentRuntimeWire.MSG_RESULT, "runtime_result_fallback_failed") {
            AgentRuntimeWire.toBundle(fallback)
        }
    }

    fun sendRequestIngestedTo(target: Messenger?, runId: String) {
        deliver(target, AgentRuntimeWire.MSG_REQUEST_INGESTED, "runtime_ingest_response_failed") {
            AgentRuntimeWire.ackBundle(runId)
        }
    }

    protected fun sendPage(target: Messenger?, rows: List<AgentRuntimeWire.CompletedRun>, allowHeaders: Boolean) {
        deliver(target, AgentRuntimeWire.MSG_DRAIN_RESULTS_RESPONSE, "runtime_drain_results_failed") {
            AgentRuntimeWire.completedRunsToBundle(rows, if (allowHeaders) context.cacheDir else null)
        }
    }

    protected fun sendActiveSnapshot(
        target: Messenger?,
        snapshots: List<AgentRuntimeWire.ActiveRunSnapshot>,
        ownerRunId: String?,
    ) {
        val runId = snapshots.firstOrNull { it.runId == ownerRunId }?.runId ?: snapshots.firstOrNull()?.runId.orEmpty()
        deliver(target, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE, "runtime_active_run_failed") {
            AgentRuntimeWire.ackBundle(runId)
        }
    }

    protected fun sendActiveSnapshots(target: Messenger?, snapshots: List<AgentRuntimeWire.ActiveRunSnapshot>) {
        deliver(target, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE, "runtime_active_runs_failed") {
            AgentRuntimeWire.activeRunsToBundle(snapshots)
        }
    }

    fun sendAttachRunResponse(runId: String, replyTo: Messenger?, attached: Boolean) {
        deliver(replyTo, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE, "runtime_attach_response_failed") {
            AgentRuntimeWire.attachRunResponseBundle(runId, attached)
        }
    }

    protected fun sendOwnerGoalResponse(target: Messenger, id: String, error: String?) {
        deliver(target, AgentRuntimeWire.MSG_SAVE_OWNER_GOAL_RESPONSE, "runtime_owner_goal_response_failed") {
            Bundle().apply {
                putString(RuntimeGoalEditCommand.REQUEST_ID, id)
                putString(RuntimeGoalEditCommand.ERROR, error)
            }
        }
    }

    fun finishWithFailure(message: String, replyTo: Messenger? = null) {
        sendResultTo(replyTo, AgentRuntimeWire.RunResult(runId = "", ok = false, content = "", error = message))
    }

    private inline fun deliver(target: Messenger?, code: Int, tag: String, payload: () -> Bundle): Boolean {
        if (target == null) return false
        return try {
            val msg = Message.obtain(null, code)
            msg.data = payload()
            AgentWireText.send(target, msg)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            warn(tag, failure)
            false
        }
    }

    private fun warn(tag: String, failure: Exception) {
        AndroidAgentLogger.warnThrottled(tag) { "Agent runtime IPC $tag: type=${failure.safeLogType()}" }
    }
}
