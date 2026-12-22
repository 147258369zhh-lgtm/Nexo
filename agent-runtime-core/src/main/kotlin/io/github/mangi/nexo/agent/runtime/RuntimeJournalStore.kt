package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload
import io.github.mangi.nexo.data.db.RuntimeRunDao
import io.github.mangi.nexo.data.repository.ExecutionLedger
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.db.RuntimeInFlightEventEntity
import io.github.mangi.nexo.data.db.RuntimeInFlightRunEntity
import io.github.mangi.nexo.data.db.RuntimeResultEntity
import io.github.zhh_lgtm.nexo.application.api.ExecutionCheckpoint
import io.github.zhh_lgtm.nexo.application.api.ExecutionCommit
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.application.api.ExecutionRunSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.ItemId
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Each lookup resolves the current database after host shutdown, restore or reopen. */
open class RuntimeJournalStore(
    protected val appContext: Context,
    private val executionStore: () -> ExecutionLedger,
    protected val runtimeDao: () -> RuntimeRunDao,
) : CheckpointWriter {
    private val deliveryMutex = Mutex()
    private data class Acknowledged(val runId: String, val source: String?)
    private val recentlyAcknowledgedRunIds = LinkedHashMap<Acknowledged, Long>()

    // --- Execution Ledger & WAITING_FOR_APPROVAL ---

    suspend fun findRun(runId: RunId): ExecutionRunSnapshot? = withContext(Dispatchers.IO) {
        executionStore().find(runId)
    }

    suspend fun listUnfinishedRuns(): List<ExecutionRunSnapshot> = withContext(Dispatchers.IO) {
        executionStore().unfinished()
    }

    suspend fun listWaitingForApproval(): List<ExecutionRunSnapshot> = withContext(Dispatchers.IO) {
        executionStore().unfinished().filter { it.state == RunState.WAITING_FOR_APPROVAL }
    }

    suspend fun timeline(runId: RunId, afterSequence: Long = -1, limit: Int = 200): List<ExecutionCommit> =
        withContext(Dispatchers.IO) {
            executionStore().timeline(runId, afterSequence, limit)
        }

    suspend fun loadCheckpoint(runId: RunId): ExecutionCheckpoint? = withContext(Dispatchers.IO) {
        executionStore().checkpoint(runId)
    }

    suspend fun saveCheckpoint(
        runId: RunId,
        payload: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ExecutionCheckpoint = withContext(Dispatchers.IO) {
        val store = executionStore()
        val current = store.find(runId) ?: error("RUN_NOT_FOUND")
        store.saveCheckpoint(runId, current.lastSequence, payload, nowMs)
    }

    suspend fun commitApprovalSuspended(
        runId: RunId,
        request: PendingApprovalRequest,
        checkpointPayload: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ExecutionCommit = withContext(Dispatchers.IO) {
        val store = executionStore()
        val current = store.find(runId) ?: error("RUN_NOT_FOUND")
        if (checkpointPayload != null) {
            store.saveCheckpoint(runId, current.lastSequence, checkpointPayload, nowMs)
        }
        store.append(
            runId,
            ExecutionFact(
                key = "approval:suspended:${request.approvalId}",
                type = RunEventType.APPROVAL_SUSPENDED,
                createdAt = nowMs,
                itemId = ItemId(NexoExecutionIds.item(runId, "approval:suspended:${request.approvalId}")),
                state = RunState.WAITING_FOR_APPROVAL,
                toolName = request.toolName.take(256),
                payloadRef = "nexo-approval://${request.approvalId}",
            ),
        )
    }

    suspend fun commitApprovalDecision(
        runId: RunId,
        approvalId: String,
        toolName: String?,
        approved: Boolean,
        scope: ApprovalGrantScope,
        reason: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        resumedRunId: String? = null,
    ): ExecutionCommit? = withContext(Dispatchers.IO) {
        val store = executionStore()
        val fact = if (approved) {
            ExecutionFact(
                key = "approval:resume:$approvalId",
                type = RunEventType.RUN_RESUMED,
                createdAt = nowMs,
                state = RunState.RUNNING,
                toolName = toolName?.take(256),
                success = true,
                payloadRef = "nexo-approval://$approvalId:${scope.wireValue}" + resumedRunId?.let { "/$it" }.orEmpty(),
            )
        } else {
            ExecutionFact(
                key = "approval:reject:$approvalId",
                type = RunEventType.RUN_FAILED,
                createdAt = nowMs,
                state = RunState.FAILED,
                toolName = toolName?.take(256),
                success = false,
                errorCode = reason?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) } ?: "APPROVAL_REJECTED",
                payloadRef = "nexo-approval://$approvalId:rejected",
            )
        }
        store.appendApprovalDecision(runId, approvalId, fact)
    }

    suspend fun commitLinkedTerminal(
        runId: RunId,
        finalState: RunState,
        resumedRunId: String,
        errorCode: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ExecutionCommit? = withContext(Dispatchers.IO) {
        val store = executionStore()
        val existing = store.find(runId) ?: return@withContext null
        if (existing.state in setOf(RunState.SUCCEEDED, RunState.FAILED, RunState.CANCELLED, RunState.INTERRUPTED)) {
            return@withContext null
        }
        val eventType = when (finalState) {
            RunState.SUCCEEDED -> RunEventType.RUN_SUCCEEDED
            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
            else -> RunEventType.RUN_FAILED
        }
        val normalizedState = when (finalState) {
            RunState.SUCCEEDED, RunState.CANCELLED, RunState.FAILED -> finalState
            else -> RunState.FAILED
        }
        store.finishApprovalChain(
            runId, resumedRunId,
            ExecutionFact(
                key = "run:linked-terminal:$resumedRunId",
                type = eventType,
                createdAt = nowMs,
                state = normalizedState,
                success = normalizedState == RunState.SUCCEEDED,
                errorCode = if (normalizedState == RunState.FAILED) {
                    errorCode?.takeIf { it.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) } ?: "RESUMED_RUN_FAILED"
                } else null,
                payloadRef = "nexo-resumed://$resumedRunId",
            ),
        )
    }

    suspend fun reconcileAbandonedRuns(
        liveRoots: Set<RunId>,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        executionStore().reconcileAbandonedRuns(nowMs, liveRoots)
    }

    // --- In-Flight Checkpoints ---

    suspend fun startInFlight(
        request: AgentRuntimeWire.RunRequest,
        ownerInstanceId: String = io.github.zhh_lgtm.nexo.run.AgentRunProcessIdentity.id,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val handoff = request.handoff ?: return false
        if (handoff.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
            !(request.operation == AgentRuntimeWire.OP_DIRECT_MEDIA && RuntimeDirectMediaActions.subjectOrNull(handoff) != null)
        ) return false
        val runId = request.runId.takeIf(String::isNotBlank) ?: return false
        withContext(Dispatchers.IO) {
            runtimeDao().replaceInFlightRun(
                RuntimeInFlightRunEntity(
                    runId = runId,
                    ownerInstanceId = ownerInstanceId,
                    operation = request.operation,
                    rewriteTargetMessageId = request.rewriteTargetMessageId,
                    handoffId = handoff.id,
                    handoffSource = handoff.source,
                    handoffPayload = handoff.payload,
                    dismissEntrySurface = handoff.dismissEntrySurfaceOnForegroundOperation,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        return true
    }

    override suspend fun appendInFlightEvent(
        runId: String,
        sortIndex: Int,
        event: AgentEvent,
        now: Long,
    ) {
        val durableEvent = event.recoveryProjection() ?: return
        withContext(Dispatchers.IO) {
            runtimeDao().appendInFlightEvent(
                event = RuntimeInFlightEventEntity(
                    runId = runId,
                    sortIndex = sortIndex,
                    eventJson = AgentEventJsonCodec.encode(durableEvent),
                ),
                updatedAt = now,
            )
        }
    }

    override suspend fun saveInFlightTranscript(runId: String, transcript: List<ConversationMessage>) =
        withContext(Dispatchers.IO) {
            runtimeDao().updateTranscript(runId, AgentConversationCodec.encodeTranscriptForStorage(transcript))
        }

    override suspend fun saveInFlightContext(runId: String, snapshot: AgentContextSnapshot) =
        withContext(Dispatchers.IO) {
            runtimeDao().updateContextSnapshot(runId, snapshot.encode())
        }

    override suspend fun removeInFlight(runId: String) {
        if (runId.isBlank()) return
        withContext(Dispatchers.IO) { runtimeDao().deleteInFlightRun(runId) }
    }

    // --- Terminal Results ---

    suspend fun addTerminalResult(completedRun: AgentRuntimeWire.CompletedRun): Boolean = withContext(Dispatchers.IO) {
        val entity = completedRun.toEntity()
        deliveryMutex.withLock {
            val staged = pendingReceipt(entity.runId)?.takeIf {
                it.source == entity.handoffSource && it.owner == entity.handoffPayload && it.handoffId == entity.handoffId
            }
            pruneAcknowledgements(System.currentTimeMillis())
            if (Acknowledged(entity.runId, null) in recentlyAcknowledgedRunIds ||
                Acknowledged(entity.runId, entity.handoffSource) in recentlyAcknowledgedRunIds
            ) {
                staged?.let(::discardReceipt)
                return@withLock false
            }
            if (!runtimeDao().publishRuntimeResult(entity)) return@withLock false
            staged?.let(::discardReceipt)
            true
        }
    }

    suspend fun listTerminalResults(): List<AgentRuntimeWire.CompletedRun> = withContext(Dispatchers.IO) {
        recoverPendingReceipts()
        deliveryMutex.withLock { runtimeDao().runtimeResults().map { it.toDomain() } }
    }

    suspend fun pendingResultPage(
        source: String? = null,
        afterCreatedAt: Long = Long.MIN_VALUE,
        afterRunId: String = "",
    ): List<AgentRuntimeWire.CompletedRun> = withContext(Dispatchers.IO) {
        recoverPendingReceipts(source)
        val dao = runtimeDao()
        val headers = if (source.isNullOrBlank()) {
            dao.pendingResultHeaders(AgentRuntimeWire.RESULT_PAGE_SIZE, afterCreatedAt, afterRunId)
        } else {
            dao.pendingResultHeadersForSource(source, AgentRuntimeWire.RESULT_PAGE_SIZE, afterCreatedAt, afterRunId)
        }
        headers.map { header ->
            AgentRuntimeWire.CompletedRun(
                AgentRuntimeWire.EntryHandoff(header.handoffId, header.handoffSource, header.handoffPayload, header.dismissEntrySurface),
                AgentRuntimeWire.RunResult(
                    header.runId, header.ok, "", contextSnapshotRef = header.runId,
                    operation = header.operation, rewriteTargetMessageId = header.rewriteTargetMessageId,
                ),
                header.createdAt,
            )
        }
    }

    suspend fun readOwnedResult(runId: String, owner: String): AgentRuntimeWire.CompletedRun? = withContext(Dispatchers.IO) {
        deliveryMutex.withLock {
            val dao = runtimeDao()
            val row = dao.ownedResult(runId, owner)
            if (row != null) return@withLock row.toDomain()
            if (owner.isNotBlank()) {
                dao.scheduledResultRows(runId).firstOrNull {
                    scheduledTaskIdFromHandoffPayload(it.handoffPayload) == owner
                }?.let { return@withLock dao.restoreResult(it).toDomain() }
            }
            if (dao.resultSource(runId) != null) return@withLock null
            stagedResult(runId, owner)
        }
    }

    suspend fun acknowledgeResult(runId: String, source: String? = null) {
        if (runId.isBlank()) return
        withContext(Dispatchers.IO) {
            deliveryMutex.withLock {
                val dao = runtimeDao()
                val staged = pendingReceipt(runId)?.takeIf { source == null || it.source == source }
                val ownsStaged = source != null && staged != null && isCommitted(staged)
                if (!dao.acknowledgeRuntimeResult(runId, source, ownsStaged)) return@withLock
                staged?.let(::discardReceipt)
                rememberAcknowledgement(runId, source, System.currentTimeMillis())
            }
        }
    }

    private fun pendingReceipt(id: String) = try {
        AgentPendingTerminalReceipt.read(appContext, id)
    } catch (failure: Exception) {
        logRecoveryFailure(failure)
        null
    }

    private fun discardReceipt(receipt: AgentPendingTerminalReceipt.Receipt) {
        try {
            AgentPendingTerminalReceipt.discardIfCurrent(appContext, receipt)
        } catch (failure: Exception) {
            logRecoveryFailure(failure)
        }
    }

    private fun isCommitted(receipt: AgentPendingTerminalReceipt.Receipt) =
        executionStore().hasTerminalResult(LegacyRunIds.runId(receipt.result.runId), receipt.reference)

    private fun stagedResult(runId: String, owner: String): AgentRuntimeWire.CompletedRun? = runCatching {
        AgentPendingTerminalReceipt.read(appContext, runId)?.takeIf {
            val scheduledOwner = owner.isNotBlank() && it.source == AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE &&
                scheduledTaskIdFromHandoffPayload(it.owner) == owner
            (it.owner == owner || scheduledOwner) && isCommitted(it)
        }?.completed()
    }.onFailure(::logRecoveryFailure).getOrNull()

    private suspend fun recoverPendingReceipts(source: String? = null) {
        for (receipt in AgentPendingTerminalReceipt.recoverAll(appContext, ::logRecoveryFailure)) {
            if (!source.isNullOrBlank() && receipt.source != source) continue
            try {
                deliveryMutex.withLock {
                    val id = receipt.result.runId
                    // A concurrent ACK or replacement invalidates the earlier directory snapshot.
                    if (AgentPendingTerminalReceipt.read(appContext, id)?.reference != receipt.reference) return@withLock
                    if (!isCommitted(receipt)) return@withLock
                    val entity = receipt.completed().toEntity()
                    if (runtimeDao().restoreMissingResult(entity)) discardReceipt(receipt)
                }
            } catch (failure: Exception) {
                logRecoveryFailure(failure)
            }
        }
    }

    private fun logRecoveryFailure(failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
            failure is Error || failure is io.github.zhh_lgtm.nexo.run.RunStopSignal
        ) throw failure
        AndroidAgentLogger.warnThrottled("runtime_receipt_recovery_failed") {
            "Runtime receipt recovery failed: type=${failure.safeLogType()}"
        }
    }

    private fun rememberAcknowledgement(runId: String, source: String?, now: Long) {
        val key = Acknowledged(runId, source)
        pruneAcknowledgements(now)
        recentlyAcknowledgedRunIds.remove(key)
        while (recentlyAcknowledgedRunIds.size >= MAX_RECENT_ACKNOWLEDGEMENTS) {
            val oldestRunId = recentlyAcknowledgedRunIds.keys.firstOrNull() ?: break
            recentlyAcknowledgedRunIds.remove(oldestRunId)
        }
        recentlyAcknowledgedRunIds[key] = now
    }

    private fun pruneAcknowledgements(now: Long) {
        recentlyAcknowledgedRunIds.entries.removeAll { (_, ackedAt) -> now - ackedAt > MAX_AGE_MS }
    }

    private fun AgentRuntimeWire.CompletedRun.toEntity(): RuntimeResultEntity {
        val stableRunId = result.runId.ifBlank { handoff.id }
        return RuntimeResultEntity(
            runId = stableRunId, handoffId = handoff.id, handoffSource = handoff.source, handoffPayload = handoff.payload,
            dismissEntrySurface = handoff.dismissEntrySurfaceOnForegroundOperation,
            ok = result.ok, content = result.content, error = result.error, reasoningContent = result.reasoningContent,
            transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(
                if (result.operation == AgentRuntimeWire.OP_DIRECT_MEDIA) emptyList() else result.transcript,
            ),
            contextSnapshotJson = result.contextSnapshot?.encode().orEmpty(),
            operation = result.operation, rewriteTargetMessageId = result.rewriteTargetMessageId,
            pauseJson = result.pause?.let(AgentRuntimeWire::pauseToJson),
            failureCode = result.failureCode, onDeviceOnly = result.onDeviceOnly, createdAt = createdAt,
        )
    }

    private fun RuntimeResultEntity.toDomain(): AgentRuntimeWire.CompletedRun = AgentRuntimeWire.CompletedRun(
        handoff = AgentRuntimeWire.EntryHandoff(handoffId, handoffSource, handoffPayload, dismissEntrySurface),
        result = AgentRuntimeWire.RunResult(
            runId = runId, ok = ok, content = content, error = error, reasoningContent = reasoningContent,
            contextSnapshot = AgentContextSnapshot.decode(contextSnapshotJson), operation = operation,
            rewriteTargetMessageId = rewriteTargetMessageId, pause = AgentRuntimeWire.pauseFromJson(pauseJson),
            failureCode = failureCode, onDeviceOnly = onDeviceOnly,
            transcript = if (operation == AgentRuntimeWire.OP_DIRECT_MEDIA) emptyList() else legacyTranscript(transcriptJson, ok, content, reasoningContent),
        ),
        createdAt = createdAt,
    )

    private fun legacyTranscript(raw: String, ok: Boolean, content: String, reasoning: String) =
        AgentConversationCodec.decodeTranscript(raw).ifEmpty {
            if (!ok || content.isBlank()) emptyList()
            else listOf(ConversationMessage(role = "assistant", content = content, reasoningContent = reasoning))
        }

    companion object {
        private const val MAX_AGE_MS = 12L * 60L * 60L * 1000L
        private const val MAX_RECENT_ACKNOWLEDGEMENTS = 32
    }
}
