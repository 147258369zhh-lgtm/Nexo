package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.os.Process
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.data.repository.NexoFullBackupArchive
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch

/**
 * Outgoing IPC delivery, persisted result/archive I/O, caller certificate verification,
 * and owner-goal edit coordination for [AgentRuntimeService].
 */
internal class RuntimeServiceIpcSupport(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val runs: RuntimeRunRegistry,
    private val guiControl: GuiControlCoordinator,
    private val isDestroyed: () -> Boolean,
    private val cancelRun: (String) -> Unit,
) {
    private val resultIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-result-io") }
    private val resultDispatcher = resultIo.asCoroutineDispatcher()
    private val resultScope = CoroutineScope(SupervisorJob() + resultDispatcher)

    fun shutdown() {
        resultIo.shutdown()
    }

    fun dispatchResultIoSuspend(block: suspend () -> Unit) {
        resultScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warnThrottled("runtime_result_io_failed") {
                    "Agent runtime result I/O failed: type=${failure.safeLogType()}"
                }
            }
        }
    }

    fun sendEventTo(target: Messenger?, event: AgentEvent) {
        if (target == null) return
        var message: Message? = null
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_EVENT).apply {
                data = AgentRuntimeWire.eventToBundle(event, context.cacheDir)
            }
            message = msg
            AgentWireText.send(target, msg)
        }.onFailure { throwable ->
            message?.data?.let(AgentWireText::close)
            AndroidAgentLogger.warnThrottled("runtime_event_delivery_failed") {
                "Agent runtime event delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    fun sendResultTo(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        try {
            resultIo.execute { sendResultNow(target, result) }
        } catch (_: RejectedExecutionException) {
            sendResultNow(target, result)
        }
    }

    fun sendResultNow(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_RESULT)
            msg.data = AgentRuntimeWire.toBundle(result, context.cacheDir)
            AgentWireText.send(target, msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_result_delivery_failed") {
                "Agent runtime result delivery failed: type=${throwable.safeLogType()}"
            }
            val fallback = AgentRuntimeWire.RunResult(
                result.runId,
                false,
                "",
                "完整结果传输失败，已保存的历史未删除。请重新打开会话恢复。",
                contextSnapshotRef = result.runId,
                operation = result.operation,
            )
            runCatching {
                target?.send(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).apply {
                    data = AgentRuntimeWire.toBundle(fallback)
                })
            }
        }
    }

    fun sendRequestIngestedTo(target: Messenger?, runId: String) {
        runCatching {
            target?.send(Message.obtain(null, AgentRuntimeWire.MSG_REQUEST_INGESTED).apply {
                data = AgentRuntimeWire.ackBundle(runId)
            })
        }
    }

    fun sendDrainedResults(
        replyTo: Messenger?,
        referencesOnly: Boolean,
        source: String?,
        afterCreatedAt: Long,
        afterRunId: String,
    ) = dispatchResultIoSuspend {
        runCatching {
            val completed = if (referencesOnly) {
                AgentRuntimeResultStore.pendingPage(context, source, afterCreatedAt, afterRunId)
            } else {
                AgentRuntimeResultStore.list(context)
                    .filter { source.isNullOrBlank() || it.handoff.source == source }
                    .take(AgentRuntimeWire.RESULT_PAGE_SIZE)
            }
            replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_DRAIN_RESULTS_RESPONSE).apply {
                data = AgentRuntimeWire.completedRunsToBundle(completed)
            })
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_drain_results_failed") {
                "Agent runtime drain results failed: type=${throwable.safeLogType()}"
            }
        }
    }

    fun activeRunSnapshots(source: String?) = runs.snapshots().filter { snapshot ->
        source == null || runs.get(snapshot.runId)?.request?.handoff?.source == source
    }

    fun sendActiveRun(replyTo: Messenger?, source: String?) {
        runCatching {
            val snapshots = activeRunSnapshots(source)
            val runId = snapshots.firstOrNull { it.runId == guiControl.state.value.ownerRunId }?.runId
                ?: snapshots.firstOrNull()?.runId.orEmpty()
            replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE).apply {
                data = AgentRuntimeWire.ackBundle(runId)
            })
        }
    }

    fun sendActiveRuns(replyTo: Messenger?, source: String?) {
        runCatching {
            replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE).apply {
                data = AgentRuntimeWire.activeRunsToBundle(activeRunSnapshots(source))
            })
        }
    }

    fun attachRun(runId: String, replyTo: Messenger?) {
        val session = runs.get(runId)?.session
        val attached = replyTo != null && runId.isNotBlank() && session?.runId == runId && session.attach(
            eventSink = { event -> sendEventTo(replyTo, event) },
            resultSink = { result -> sendResultTo(replyTo, result) },
            onReplayComplete = { sendAttachRunResponse(runId, replyTo, attached = true) },
        )
        if (!attached) sendAttachRunResponse(runId, replyTo, attached = false)
    }

    fun sendAttachRunResponse(runId: String, replyTo: Messenger?, attached: Boolean) {
        runCatching {
            replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE).apply {
                data = AgentRuntimeWire.attachRunResponseBundle(runId, attached)
            })
        }
    }

    fun finishWithFailure(message: String, replyTo: Messenger? = null) {
        sendResultTo(replyTo, AgentRuntimeWire.RunResult(runId = "", ok = false, content = "", error = message))
    }

    suspend fun persistRunArtifacts(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>,
    ) {
        persistCompletedRun(request, result)
        runCatching { persistArchivedRun(request, result, events) }
            .onFailure { throwable ->
                AndroidAgentLogger.error("Agent runtime archive persistence failed: type=${throwable.safeLogType()}")
            }
    }

    private suspend fun persistCompletedRun(request: AgentRuntimeWire.RunRequest, result: AgentRuntimeWire.RunResult) {
        val handoff = request.handoff ?: return
        AgentRuntimeResultStore.add(context, AgentRuntimeWire.CompletedRun(handoff, result, System.currentTimeMillis()))
    }

    private suspend fun persistArchivedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>,
    ) {
        val handoff = request.handoff ?: return
        AgentExternalArchivePayload.from(handoff.payload) ?: return
        val userImagePreviews = if (handoff.source == AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE) {
            request.images.asSequence().take(MAX_ARCHIVED_USER_IMAGE_PREVIEWS)
                .mapNotNull { image -> AgentImageCodec.previewFromReference(context, image)?.reference }.toList()
        } else emptyList()
        AgentRunArchiveStore.add(
            context,
            AgentRunArchiveStore.ArchivedRun(handoff, events, result, System.currentTimeMillis(), userImagePreviews),
        )
    }

    fun saveOwnerGoal(data: Bundle, replyTo: Messenger) {
        val id = data.getString(RuntimeGoalEditCommand.REQUEST_ID)?.takeIf { it.length == 36 } ?: return
        serviceScope.launch(Dispatchers.IO) {
            val error = try {
                val request = RuntimeGoalEditCommand.decode(data)
                val ledger = NexoExecutionStore.get(context)
                NexoBackupOperations.exclusive {
                    RuntimeGoalEditor(
                        runs = runs,
                        workflows = GoalPlanNotepadStore.get(context),
                        requireSettled = { session, drained -> ledger.requireGoalEditSettled(session, drained) },
                        cancel = { run ->
                            mainHandler.post {
                                if (!isDestroyed() && request.remainingMs() > 0 && runs.contains(run)) cancelRun(run.runId)
                            }
                        },
                        canCommit = { !isDestroyed() && !NexoFullBackupArchive.hasPendingRestore(context) },
                    ).save(request)
                }
                null
            } catch (failure: Exception) {
                RuntimeGoalEditCommand.failureCode(failure)
            }
            runCatching {
                replyTo.send(Message.obtain(null, AgentRuntimeWire.MSG_SAVE_OWNER_GOAL_RESPONSE).apply {
                    this.data = Bundle().apply {
                        putString(RuntimeGoalEditCommand.REQUEST_ID, id)
                        putString(RuntimeGoalEditCommand.ERROR, error)
                    }
                })
            }
        }
    }

    fun externalHandoffSource(uid: Int): String? {
        val pm = context.packageManager
        val packages = runCatching { pm.getPackagesForUid(uid) }.getOrNull()
        return AgentRuntimeCallerPolicy.externalHandoffSource(uid, Process.myUid(), packages) { packageName, sha256 ->
            val digest = sha256FingerprintBytes(sha256)
            digest != null && runCatching {
                pm.hasSigningCertificate(packageName, digest, PackageManager.CERT_INPUT_SHA256)
            }.getOrDefault(false)
        }
    }

    private companion object {
        const val MAX_ARCHIVED_USER_IMAGE_PREVIEWS = 4
    }
}

internal fun AgentRuntimeWire.RunRequest.admissionFailureResult(
    isBudgetPaused: Boolean,
): AgentRuntimeWire.RunResult = AgentRuntimeWire.RunResult(
    runId = runId,
    ok = false,
    content = "",
    error = if (isBudgetPaused) "目标的累计预算已用尽。请先在卡片中调高预算，再继续现有成果。" else "执行记录无法保存，本次任务未启动",
    failureCode = if (isBudgetPaused) "WORKFLOW_GOAL_BUDGET_PAUSED" else null,
)
