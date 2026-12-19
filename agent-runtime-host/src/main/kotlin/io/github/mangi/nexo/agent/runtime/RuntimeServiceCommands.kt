package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.os.Process
import io.github.mangi.nexo.agent.approval.PluginChatAudit
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Authenticates the sender and transfers accepted messages to the runtime queues. */
class RuntimeServiceCommands<R : RuntimeRunHandle<*>>(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val ingress: RuntimeIngressQueue,
    private val runs: RuntimeRunRegistry<R>,
    private val ipc: RuntimeServiceIpcSupport<R>,
    private val approvals: RuntimeApprovalSuspensions,
    private val cancelExecution: (RunId, String) -> Unit,
    private val handleApprovalDecision: suspend (AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean,
    private val ingestRunRequest: (AgentRuntimeWire.IncomingRunRequest, Messenger?, Boolean) -> Unit,
    private val publishExecutionState: () -> Unit,
) {
    /** True means an asynchronous owner or the start decoder now owns descriptor cleanup. */
    fun handleIncomingMessage(msg: Message): Boolean {
        val isNexo = AgentRuntimeCallerPolicy.isNexoUid(msg.sendingUid, Process.myUid())
        val externalSource = if (isNexo) null else ipc.externalHandoffSource(msg.sendingUid)
        if (!isNexo && externalSource == null) return false
        when (msg.what) {
            AgentRuntimeWire.MSG_START_RUN -> {
                handleStartRunMessage(msg, externalSource, isNexo)
                return true
            }
            AgentRuntimeWire.MSG_CANCEL -> {
                val runId = msg.data?.let(AgentRuntimeWire::runIdFromBundle).orEmpty()
                if (runId.isNotBlank()) ingress.dispatchRuntimeIngress("runtime_cancel_ingress_failed") {
                    if (isNexo) ipc.dispatchResultIoSuspend {
                        approvals.cancel(context, runId)
                    }
                    runs.get(runId)?.takeIf {
                        AgentRuntimeCallerPolicy.mayAccessRun(externalSource, it.request.handoff?.source)
                    }?.let { run ->
                        cancelExecution(NexoRunMapper.fromLegacy(run.request).request.runId, "user_request")
                    }
                }
            }
            AgentRuntimeWire.MSG_ACK_RESULT -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return false)
                ipc.dispatchResultIoSuspend {
                    // The live slot may have been reused. Verify the source against the stored result.
                    AgentRuntimeResultStore.remove(context, runId, externalSource)
                }
            }
            AgentRuntimeWire.MSG_READ_CONTEXT_RESULT, AgentRuntimeWire.MSG_READ_CONTEXT_RESULT_FD -> {
                val descriptor = msg.what == AgentRuntimeWire.MSG_READ_CONTEXT_RESULT_FD
                val data = msg.data ?: return false
                if (descriptor && !isNexo) return false
                ipc.readOwnedResult(data, msg.replyTo, descriptor, externalSource)
                return true
            }
            AgentRuntimeWire.MSG_DRAIN_RESULTS -> ipc.sendDrainedResults(
                msg.replyTo,
                msg.data?.getBoolean("complete_result_refs") == true,
                externalSource ?: msg.data?.getString("handoff_source"),
                msg.data?.getLong(AgentRuntimeWire.KEY_RESULT_AFTER_CREATED_AT, Long.MIN_VALUE) ?: Long.MIN_VALUE,
                msg.data?.getString(AgentRuntimeWire.KEY_RESULT_AFTER_RUN_ID).orEmpty(),
                allowHeaderTransport = isNexo && msg.data?.getBoolean(RuntimeResultPaging.ACCEPT_HEADERS) == true,
            )
            AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN -> ipc.sendActiveRun(msg.replyTo, externalSource)
            AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS -> ipc.sendActiveRuns(msg.replyTo, externalSource)
            AgentRuntimeWire.MSG_SUPPLEMENT -> if (isNexo) handleSupplementMessage(msg)
            AgentRuntimeWire.MSG_RUN_CONTROL -> if (isNexo) handleRunControlMessage(msg)
            AgentRuntimeWire.MSG_SAVE_OWNER_GOAL -> if (isNexo) {
                val data = msg.data ?: return false
                val replyTo = msg.replyTo ?: return false
                return ipc.saveOwnerGoal(data, replyTo)
            }
            AgentRuntimeWire.MSG_APPROVAL_DECISION -> if (isNexo) {
                val payload = msg.data?.let(AgentRuntimeWire::approvalDecisionFromBundle) ?: return false
                val replyTo = msg.replyTo
                serviceScope.launch(Dispatchers.IO) {
                    val accepted = handleApprovalDecision(payload)
                    runCatching {
                        replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_APPROVAL_DECISION_RESPONSE).apply {
                            data = AgentRuntimeWire.ackBundle(payload.runId).apply { putBoolean("accepted", accepted) }
                        })
                    }
                }
            }
            AgentRuntimeWire.MSG_ATTACH_RUN -> {
                val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return false)
                val replyTo = msg.replyTo
                ingress.dispatchRuntimeIngress(
                    operation = "runtime_attach_ingress_failed",
                    onRejected = { ipc.sendAttachRunResponse(runId, replyTo, attached = false) },
                ) {
                    ipc.attachRun(runId, replyTo, externalSource)
                }
            }
        }
        return false
    }

    private fun handleStartRunMessage(msg: Message, externalSource: String?, isNexo: Boolean) {
        val data = msg.data ?: run {
            ipc.finishWithFailure("Agent Runtime 请求缺少消息体", msg.replyTo)
            return
        }
        val incoming = runCatching { AgentRuntimeWire.incomingRunRequestFromBundle(data) }.getOrElse { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_invalid_start_request") {
                "Agent runtime rejected invalid start request: type=${throwable.safeLogType()}"
            }
            ipc.finishWithFailure("Agent Runtime 请求格式无效", msg.replyTo)
            return
        }
        val request = incoming.request
        if (request.runId.isBlank() || (request.operation != AgentRuntimeWire.OP_COMPACT && !request.resumeFromApproval &&
                request.prompt.isBlank() && incoming.images.isEmpty() && !incoming.hasDeferredPrompt)) {
            incoming.close()
            ipc.finishWithFailure("Agent Runtime 请求缺少 runId 或用户输入", msg.replyTo)
            return
        }
        if (request.resumedFromRunId != null || request.resumeFromApproval ||
            !AgentRuntimeCallerPolicy.mayStartRun(externalSource, request.handoff?.source, request.operation)
        ) {
            incoming.close()
            ipc.finishWithFailure("Agent Runtime 请求来源不匹配", msg.replyTo)
            return
        }
        submitStartRun(incoming, msg.replyTo, isNexo)
    }

    private fun handleRunControlMessage(msg: Message) {
        val data = msg.data ?: return
        val runId = AgentRuntimeWire.runIdFromBundle(data)
        val run = runs.get(runId)
        val accepted = run != null && !run.preparing && !run.session.isTerminal && when (data.getString("command")) {
            "pause" -> { run.session.controller.pause(); true }
            "resume" -> { run.session.controller.resume(); true }
            else -> false
        }
        runCatching { msg.replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_RUN_CONTROL_RESPONSE).apply {
            this.data = AgentRuntimeWire.ackBundle(runId).apply { putBoolean("accepted", accepted) }
        }) }
    }

    private fun handleSupplementMessage(msg: Message) {
        val id = AgentRuntimeWire.runIdFromBundle(msg.data)
        val text = msg.data.getString("supplement_text").orEmpty().trim()
        val queueId = msg.data.getString("queue_id")
        val sourcePluginIds = msg.data.getStringArrayList("source_plugin_ids").orEmpty().toSet()
        val sourcePluginRequests = msg.data.getStringArrayList("source_plugin_request_ids").orEmpty().toSet()
        val replyTo = msg.replyTo
        ingress.dispatchRuntimeIngress(
            operation = "runtime_supplement_ingress_failed",
            onRejected = {
                runCatching {
                    replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT_RESPONSE).apply {
                        data = AgentRuntimeWire.ackBundle(id).apply { putBoolean("accepted", false) }
                    })
                }
            },
        ) {
            val run = runs.get(id)
            val receipt = run?.takeIf { text.length in 1..12_000 }
                ?.supplement(text, queueId, sourcePluginIds, sourcePluginRequests)
            val accepted = receipt != null
            if (receipt != null) {
                PluginChatAudit.linkRun(
                    context.applicationContext, NexoRunMapper.canonicalRunId(id).value, sourcePluginRequests, "supplement", receipt.index,
                )
            }
            if (accepted) mainHandler.post { publishExecutionState() }
            runCatching {
                replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_SUPPLEMENT_RESPONSE).apply {
                    data = AgentRuntimeWire.ackBundle(id).apply { putBoolean("accepted", accepted) }
                })
            }
        }
    }

    private fun submitStartRun(incoming: AgentRuntimeWire.IncomingRunRequest, replyTo: Messenger?, isNexoProcess: Boolean) {
        ingress.submitStart(
            closeRequest = incoming::close,
            onStopped = { point ->
                if (point == RuntimeIngressQueue.StopPoint.AFTER_ENQUEUE) ipc.sendRequestIngestedTo(replyTo, incoming.request.runId)
                ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(incoming.request.runId, false, "", "Agent Runtime 服务已停止"))
            },
            onFailed = { failure ->
                AndroidAgentLogger.warnThrottled("runtime_ingress_failed") {
                    "Agent runtime ingress failed: type=${failure.safeLogType()}"
                }
                if (ingress.isStopped) ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(incoming.request.runId, false, "", "Agent Runtime 服务已停止"))
                else ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(incoming.request.runId, false, "", "Agent Runtime 无法受理请求"))
            },
        ) { ingestRunRequest(incoming, replyTo, isNexoProcess) }
    }
}

fun RuntimeIngressQueue.dispatchRuntimeIngress(operation: String, onRejected: () -> Unit = {}, block: () -> Unit) = dispatch(
    onRejected = onRejected,
    onDispatchRejected = { AndroidAgentLogger.info("Agent runtime ingress deferred after service stop") },
    onFailed = { failure ->
        AndroidAgentLogger.warnThrottled(operation) { "Agent runtime ingress operation failed: type=${failure.safeLogType()}" }
    },
    operation = block,
)
