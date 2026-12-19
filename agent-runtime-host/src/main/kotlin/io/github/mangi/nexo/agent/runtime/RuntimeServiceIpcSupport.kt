package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import android.os.Process
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.application.backup.NexoRestoreLock
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Persisted result/archive I/O, caller certificate verification,
 * and owner-goal edit coordination for the runtime service.
 */
class RuntimeServiceIpcSupport<R : RuntimeRunHandle<*>>(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val mainHandler: Handler,
    private val runs: RuntimeRunRegistry<R>,
    private val guiControl: GuiControlCoordinator,
    private val isDestroyed: () -> Boolean,
    private val cancelRun: (String) -> Unit,
) : RuntimeIpcDelivery(context) {
    fun readOwnedResult(data: Bundle, replyTo: Messenger?, descriptor: Boolean, externalSource: String?) {
        val runId = AgentRuntimeWire.runIdFromBundle(data)
        val job = dispatchResultIoSuspend {
            val owner = RuntimeResultPaging.readOwner(data, descriptor)
            val target = AgentRuntimeResultStore.readOwned(context, runId, owner)
                ?.takeIf { AgentRuntimeCallerPolicy.mayAccessRun(externalSource, it.handoff.source) }
            sendResultNow(
                replyTo,
                target?.result ?: AgentRuntimeWire.RunResult(runId, false, "", "完整运行结果不可用", contextSnapshotRef = runId),
            )
        }
        // Also runs if the dispatcher rejects work during shutdown before the coroutine starts.
        job.invokeOnCompletion { AgentRuntimeWire.closeImageDescriptors(data) }
    }

    fun sendDrainedResults(
        replyTo: Messenger?,
        referencesOnly: Boolean,
        source: String?,
        afterCreatedAt: Long,
        afterRunId: String,
        allowHeaderTransport: Boolean,
    ) = dispatchResultIoSuspend {
        val completed = if (referencesOnly) {
            AgentRuntimeResultStore.pendingPage(context, source, afterCreatedAt, afterRunId)
        } else {
            AgentRuntimeResultStore.list(context)
                .filter { source.isNullOrBlank() || it.handoff.source == source }
                .take(AgentRuntimeWire.RESULT_PAGE_SIZE)
        }
        sendPage(replyTo, completed, allowHeaderTransport && referencesOnly)
    }

    private fun activeRunSnapshots(source: String?) = runs.snapshots().filter { snapshot ->
        AgentRuntimeCallerPolicy.mayAccessRun(source, snapshot.handoffSource)
    }

    fun sendActiveRun(replyTo: Messenger?, source: String?) {
        sendActiveSnapshot(replyTo, activeRunSnapshots(source), guiControl.state.value.ownerRunId)
    }

    fun sendActiveRuns(replyTo: Messenger?, source: String?) {
        sendActiveSnapshots(replyTo, activeRunSnapshots(source))
    }

    fun attachRun(runId: String, replyTo: Messenger?, externalSource: String?) {
        val session = runs.get(runId)?.takeIf {
            AgentRuntimeCallerPolicy.mayAccessRun(externalSource, it.request.handoff?.source)
        }?.session
        val attached = replyTo != null && runId.isNotBlank() && session?.runId == runId && session.attach(
            eventSink = { event -> sendEventTo(replyTo, event) },
            resultSink = { result -> sendResultTo(replyTo, result) },
            onReplayComplete = { sendAttachRunResponse(runId, replyTo, attached = true) },
        )
        if (!attached) sendAttachRunResponse(runId, replyTo, attached = false)
    }

    suspend fun persistRunArtifacts(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>,
    ) {
        persistCompletedRun(request, result)
        try {
            persistArchivedRun(request, result, events)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.error("Agent runtime archive persistence failed: type=${failure.safeLogType()}")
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

    fun saveOwnerGoal(data: Bundle, replyTo: Messenger): Boolean {
        val id = data.getString(RuntimeGoalEditCommand.REQUEST_ID)?.takeIf { it.length == 36 } ?: return false
        val job = serviceScope.launch(Dispatchers.IO) {
            val error = try {
                val request = RuntimeGoalEditCommand.decode(data)
                val ledger = NexoExecutionStore.get(context)
                NexoBackupOperations.exclusive {
                    RuntimeGoalEditor(
                        reserve = runs::reserveGoalEdit,
                        workflows = GoalPlanNotepadStore.get(context),
                        requireSettled = { session, drained -> ledger.requireGoalEditSettled(session, drained) },
                        cancel = { run ->
                            mainHandler.post {
                                if (!isDestroyed() && request.remainingMs() > 0 && runs.contains(run)) cancelRun(run.runId)
                            }
                        },
                        canCommit = { !isDestroyed() && !NexoRestoreLock.hasPendingRestore(context) },
                    ).save(request)
                }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: io.github.mangi.nexo.data.repository.NexoBackupBusyException) {
                RuntimeGoalEditCommand.BUSY
            } catch (failure: Exception) {
                RuntimeGoalEditCommand.failureMessage(failure.message)
            }
            sendOwnerGoalResponse(replyTo, id, error)
        }
        job.invokeOnCompletion { AgentRuntimeWire.closeImageDescriptors(data) }
        return true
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

fun AgentRuntimeWire.RunRequest.admissionFailureResult(
    isBudgetPaused: Boolean,
): AgentRuntimeWire.RunResult = AgentRuntimeWire.RunResult(
    runId = runId,
    ok = false,
    content = "",
    error = if (isBudgetPaused) "目标的累计预算已用尽。请先在卡片中调高预算，再继续现有成果。" else "执行记录无法保存，本次任务未启动",
    failureCode = if (isBudgetPaused) "WORKFLOW_GOAL_BUDGET_PAUSED" else null,
)
