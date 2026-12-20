package io.github.mangi.nexo.agent.runtime

import android.os.Handler
import android.os.Messenger
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Admission owns an input envelope until it is rejected, attached or transferred to a live run. */
class RuntimeServiceAdmission<R : RuntimeRunHandle<AgentRuntimeSession>>(
    private val ingress: RuntimeIngressQueue,
    private val runs: RuntimeRunRegistry<R>,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val ipc: RuntimeIpcDelivery,
    private val applicationApi: () -> NexoRunApplicationApi<R>,
    private val resolveContext: (AgentRuntimeWire.RunRequest) -> NexoRunContext,
    private val models: RuntimeRequestModels,
    private val sessions: RuntimeSessionFactory<R>,
    private val localPermissions: () -> AgentRuntimePolicy.Permissions,
    private val rootGranted: () -> Boolean,
    private val acquireExecution: (String, Boolean, () -> Unit) -> Boolean,
    private val keepAlive: () -> Unit,
    private val cancelRun: (String) -> Unit,
    private val execution: RuntimeServiceExecution<R>,
    private val publishExecutionState: () -> Unit,
) {
    private val destroyed: Boolean get() = ingress.isStopped

    fun ingestRunRequest(incoming: AgentRuntimeWire.IncomingRunRequest, replyTo: Messenger?, isNexoProcess: Boolean) {
        val entry = incoming.request
        val admitted = if (isNexoProcess) entry else entry.copy(config = entry.config.forHookSnapshot())
        val run = admitRun(admitted, replyTo, incoming) ?: return
        serviceScope.launch(Dispatchers.IO) {
            val prepared = runCatching {
                models.prepareIncomingRequest(incoming, run, isNexoProcess)
            }
            mainHandler.post {
                run.releaseIncoming()
                if (destroyed || !runs.contains(run)) return@post
                if (run.session.controller.isCancelled) {
                    execution.failBeforeExecution(run, "已停止")
                    return@post
                }
                prepared.fold(
                    onSuccess = { request ->
                        val permissions = localPermissions()
                        run.prepared(request.copy(config = AgentRuntimePolicy.constrain(request.config, permissions)))
                        execution.launchClaimed(run)
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_request_prepare_failed") {
                            "Agent runtime request preparation failed: type=${throwable.safeLogType()}"
                        }
                        execution.failBeforeExecution(
                            run,
                            when (throwable) {
                                is AgentRuntimeImageTransfer.ImageTransferException -> throwable.message ?: "Agent Runtime 无法读取图片"
                                is RuntimeRequestModels.RuntimeConfigUnavailableException -> "请先在 Nexo 中配置可用的模型"
                                else -> "Agent Runtime 无法准备请求"
                            },
                        )
                    },
                )
            }
        }
    }

    fun startRun(request: AgentRuntimeWire.RunRequest, replyTo: Messenger? = null) {
        ingress.dispatchRuntimeIngress(
            operation = "runtime_start_ingress_failed",
            onRejected = { ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "Agent Runtime 服务已停止")) },
        ) {
            admitPreparedRun(request, replyTo)
        }
    }

    fun admitPreparedRun(request: AgentRuntimeWire.RunRequest, replyTo: Messenger?): Boolean {
        val run = admitRun(request, replyTo) ?: return false
        run.prepared(request)
        return execution.launchClaimed(run)
    }

    private fun admitRun(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest? = null,
    ): R? {
        if (destroyed) {
            incoming?.close()
            ipc.sendRequestIngestedTo(replyTo, request.runId)
            ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "Agent Runtime 服务已停止"))
            return null
        }
        val admission = try {
            val api = applicationApi()
            api.admit(request, resolveContext = resolveContext) { durableExecution ->
                sessions.create(request, replyTo, incoming, durableExecution, api)
            }
        } catch (failure: Exception) {
            incoming?.close()
            ipc.sendRequestIngestedTo(replyTo, request.runId)
            val isBudgetPaused = failure.message == "WORKFLOW_GOAL_BUDGET_PAUSED"
            if (!isBudgetPaused) {
                AndroidAgentLogger.error("Canonical run admission failed: type=${failure.safeLogType()}")
            }
            ipc.sendResultTo(replyTo, request.admissionFailureResult(isBudgetPaused))
            return null
        }

        if (destroyed) {
            when (admission) {
                is RuntimeRunRegistry.Admission.Accepted -> {
                    admission.run.session.controller.cancel()
                    execution.failBeforeExecution(admission.run, "Agent Runtime 服务已停止")
                }
                else -> {
                    incoming?.close()
                    ipc.sendRequestIngestedTo(replyTo, request.runId)
                    ipc.sendResultNow(replyTo, AgentRuntimeWire.RunResult(request.runId, false, "", "Agent Runtime 服务已停止"))
                }
            }
            return null
        }

        val run = when (admission) {
            is RuntimeRunRegistry.Admission.Accepted -> admission.run
            is RuntimeRunRegistry.Admission.Duplicate -> {
                incoming?.close()
                ipc.sendRequestIngestedTo(replyTo, request.runId)
                if (replyTo != null) {
                    val attached = admission.run.session.attach(
                        eventSink = { event -> ipc.sendEventTo(replyTo, event) },
                        resultSink = { result -> ipc.sendResultTo(replyTo, result) },
                    )
                    if (!attached) ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(
                        request.runId, false, "", "任务已结束，请恢复完整结果",
                        contextSnapshotRef = request.runId, operation = request.operation,
                    ))
                }
                return null
            }
            is RuntimeRunRegistry.Admission.Rejected -> {
                incoming?.close()
                ipc.sendRequestIngestedTo(replyTo, request.runId)
                AndroidAgentLogger.debug { "Agent runtime request rejected: code=${admission.code}" }
                ipc.sendResultTo(replyTo, AgentRuntimeWire.RunResult(
                    request.runId, false, "", admission.message, failureCode = admission.code,
                    operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
                ))
                return null
            }
        }

        val isBackgroundTaskRun =
            request.handoff?.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE ||
                request.handoff?.source == AgentRuntimeWire.A2A_HANDOFF_SOURCE ||
                request.modelSessionId.startsWith("scheduled-task:")
        val allowBoundFallback = rootGranted() || isBackgroundTaskRun
        val executionHeld = acquireExecution("run:${request.runId}", allowBoundFallback) {
            mainHandler.post { cancelRun(request.runId) }
        }
        if (!executionHeld && !allowBoundFallback) {
            execution.failBeforeExecution(run, "无法启动后台执行服务，请返回 Nexo 后重试")
            return null
        }
        admission.replacedRuns.forEach { cancelRun(it.runId) }
        runCatching {
            keepAlive()
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_keep_alive_start_failed") {
                "Agent runtime keep-alive start failed: type=${throwable.safeLogType()}"
            }
        }
        publishExecutionState()
        return run
    }
}
