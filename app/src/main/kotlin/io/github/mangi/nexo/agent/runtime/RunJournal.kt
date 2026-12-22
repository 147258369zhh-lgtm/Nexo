package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.AgentToolBatchRecovery
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.db.RuntimeArchiveEventEntity
import io.github.mangi.nexo.data.db.RuntimeArchiveRunEntity
import io.github.mangi.nexo.data.db.RuntimeArchiveRunWithEvents
import io.github.mangi.nexo.data.db.RuntimeInFlightEventEntity
import io.github.mangi.nexo.data.db.RuntimeInFlightRunEntity
import io.github.mangi.nexo.data.db.RuntimeResultEntity
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoRunDatabase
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
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single-truth durable persistence journal for Nexo runs, backed exclusively by `nexo_run.db`
 * (`NexoExecutionStore` ledger tables + `NexoRunDatabase.runtimeRunDao()`).
 *
 * Replaces all legacy shadow `.jsonl` recorders and unifies checkpoints, terminal outbox results,
 * external archives, and 0-thread `WAITING_FOR_APPROVAL` suspension checkpoints under suspend I/O.
 */
internal class RunJournal(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val deliveryMutex = Mutex()
    private val recentlyAcknowledgedRunIds = LinkedHashMap<String, Long>()

    private fun executionStore(): NexoExecutionStore = NexoExecutionStore.get(appContext)
    private fun runtimeDao() = NexoRunDatabase.get(appContext).runtimeRunDao()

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
    ): ExecutionCommit = withContext(Dispatchers.IO) {
        val store = executionStore()
        val fact = if (approved) {
            ExecutionFact(
                key = "approval:resume:$approvalId",
                type = RunEventType.RUN_RESUMED,
                createdAt = nowMs,
                state = RunState.RUNNING,
                toolName = toolName?.take(256),
                success = true,
                payloadRef = "nexo-approval://$approvalId:${scope.wireValue}",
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
        store.append(runId, fact)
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
        store.append(
            runId,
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
        ownerInstanceId: String = AgentRuntimeProcessIdentity.id,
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

    suspend fun appendInFlightEvent(
        runId: String,
        sortIndex: Int,
        event: AgentEvent,
        now: Long = System.currentTimeMillis(),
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

    suspend fun listInFlight(): List<AgentRunCheckpointStore.Checkpoint> = withContext(Dispatchers.IO) {
        runtimeDao().inFlightRuns().map { stored ->
            AgentRunCheckpointStore.Checkpoint(
                runId = stored.run.runId,
                ownerInstanceId = stored.run.ownerInstanceId,
                contextSnapshot = AgentContextSnapshot.decode(stored.run.contextSnapshotJson),
                operation = stored.run.operation,
                rewriteTargetMessageId = stored.run.rewriteTargetMessageId,
                transcript = AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.decodeTranscript(stored.run.transcriptJson)),
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = stored.run.handoffId,
                    source = stored.run.handoffSource,
                    payload = stored.run.handoffPayload,
                    dismissEntrySurfaceOnForegroundOperation = stored.run.dismissEntrySurface,
                ),
                events = stored.events.sortedBy { it.sortIndex }.mapNotNull { AgentEventJsonCodec.decode(it.eventJson) },
                createdAt = stored.run.createdAt,
                updatedAt = stored.run.updatedAt,
            )
        }
    }

    suspend fun saveInFlightTranscript(runId: String, transcript: List<AgentModelClient.ConversationMessage>) =
        withContext(Dispatchers.IO) {
            runtimeDao().updateTranscript(runId, AgentConversationCodec.encodeTranscriptForStorage(transcript))
        }

    suspend fun saveInFlightContext(runId: String, snapshot: AgentContextSnapshot) =
        withContext(Dispatchers.IO) {
            runtimeDao().updateContextSnapshot(runId, snapshot.encode())
        }

    suspend fun removeInFlight(runId: String) {
        if (runId.isBlank()) return
        withContext(Dispatchers.IO) { runtimeDao().deleteInFlightRun(runId) }
    }

    // --- Terminal Results ---

    suspend fun addTerminalResult(completedRun: AgentRuntimeWire.CompletedRun): Boolean = withContext(Dispatchers.IO) {
        val entity = completedRun.toEntity()
        deliveryMutex.withLock {
            pruneAcknowledgements(System.currentTimeMillis())
            if (recentlyAcknowledgedRunIds.containsKey(entity.runId)) {
                AgentPendingTerminalReceipt.discard(appContext, entity.runId)
                return@withLock false
            }
            runtimeDao().upsertRuntimeResult(entity)
            AgentPendingTerminalReceipt.discard(appContext, entity.runId)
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
        val staged = stagedResult(runId, owner)
        try {
            val dao = runtimeDao()
            val direct = dao.ownedResult(runId, owner)?.toDomain()
            val archiveOwned = direct ?: dao.scheduledResultRows(runId)
                .firstOrNull { row ->
                    io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload(row.handoffPayload) == owner
                }
                ?.let { row -> dao.restoreResult(row).toDomain() }
            archiveOwned ?: staged
        } catch (failure: Exception) {
            staged ?: throw failure
        }
    }

    suspend fun acknowledgeResult(runId: String, source: String? = null) {
        if (runId.isBlank()) return
        withContext(Dispatchers.IO) {
            deliveryMutex.withLock {
                val dao = runtimeDao()
                if (source != null && !dao.hasRuntimeResultForSource(runId, source)) {
                    val receipt = AgentPendingTerminalReceipt.read(appContext, runId)
                    if (receipt?.source != source || !AgentPendingTerminalReceipt.isCommitted(appContext, receipt)) return@withLock
                }
                dao.acknowledgeRuntimeResult(runId)
                AgentPendingTerminalReceipt.discard(appContext, runId)
                rememberAcknowledgement(runId, System.currentTimeMillis())
            }
        }
    }

    // --- External Run Archives ---

    suspend fun addArchive(run: AgentRunArchiveStore.ArchivedRun) = withContext(Dispatchers.IO) {
        val compacted = run.copy(events = compactArchiveEvents(run.events))
        val archiveRunId = compacted.result.runId.ifBlank { compacted.handoff.id }
        runtimeDao().replaceArchivedRun(
            run = compacted.toArchiveEntity(archiveRunId),
            events = compacted.events.mapIndexed { index, event ->
                RuntimeArchiveEventEntity(
                    archiveRunId = archiveRunId,
                    sortIndex = index,
                    eventJson = AgentEventJsonCodec.encode(event),
                )
            },
        )
    }

    suspend fun listArchives(): List<AgentRunArchiveStore.ArchivedRun> = withContext(Dispatchers.IO) {
        runtimeDao().archivedRuns().mapNotNull { it.toArchiveDomain() }
    }

    suspend fun removeArchive(runId: String) {
        if (runId.isBlank()) return
        withContext(Dispatchers.IO) { runtimeDao().deleteArchivedRun(runId) }
    }

    private fun stagedResult(runId: String, owner: String): AgentRuntimeWire.CompletedRun? = runCatching {
        AgentPendingTerminalReceipt.read(appContext, runId)?.takeIf {
            (it.owner == owner ||
                io.github.mangi.nexo.fork.tasks.scheduledTaskIdFromHandoffPayload(it.owner) == owner) &&
                AgentPendingTerminalReceipt.isCommitted(appContext, it)
        }?.completed()
    }.onFailure(::logRecoveryFailure).getOrNull()

    private suspend fun recoverPendingReceipts(source: String? = null) {
        val pending = AgentPendingTerminalReceipt.recoverAll(appContext)
            .filter { source.isNullOrBlank() || it.source == source }
            .toList()
        for (receipt in pending) {
            runCatching {
                if (AgentPendingTerminalReceipt.isCommitted(appContext, receipt)) addTerminalResult(receipt.completed())
            }.onFailure(::logRecoveryFailure)
        }
    }

    private fun logRecoveryFailure(failure: Throwable) = AndroidAgentLogger.warnThrottled("runtime_receipt_recovery_failed") {
        "Runtime receipt recovery failed: type=${failure.safeLogType()}"
    }

    private fun rememberAcknowledgement(runId: String, now: Long) {
        pruneAcknowledgements(now)
        recentlyAcknowledgedRunIds.remove(runId)
        while (recentlyAcknowledgedRunIds.size >= MAX_RECENT_ACKNOWLEDGEMENTS) {
            val oldestRunId = recentlyAcknowledgedRunIds.keys.firstOrNull() ?: break
            recentlyAcknowledgedRunIds.remove(oldestRunId)
        }
        recentlyAcknowledgedRunIds[runId] = now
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

    private fun AgentRunArchiveStore.ArchivedRun.toArchiveEntity(archiveRunId: String): RuntimeArchiveRunEntity =
        RuntimeArchiveRunEntity(
            archiveRunId = archiveRunId, runId = result.runId, handoffId = handoff.id, handoffSource = handoff.source,
            handoffPayload = handoff.payload, dismissEntrySurface = handoff.dismissEntrySurfaceOnForegroundOperation,
            ok = result.ok, content = result.content, error = result.error, reasoningContent = result.reasoningContent,
            transcriptJson = AgentConversationCodec.encodeTranscriptForStorage(result.transcript),
            contextSnapshotJson = result.contextSnapshot?.encode().orEmpty(), operation = result.operation,
            rewriteTargetMessageId = result.rewriteTargetMessageId,
            userImagePreviewsJson = JSONArray(MediaArtifactStore.externalizeImageRefs(appContext, userImagePreviews)).toString(),
            createdAt = createdAt,
        )

    private fun RuntimeArchiveRunWithEvents.toArchiveDomain(): AgentRunArchiveStore.ArchivedRun? = runCatching {
        AgentRunArchiveStore.ArchivedRun(
            handoff = AgentRuntimeWire.EntryHandoff(
                run.handoffId, AgentConversationIdentity.sourceFromStoredArchive(run.handoffSource),
                run.handoffPayload, run.dismissEntrySurface,
            ),
            result = AgentRuntimeWire.RunResult(
                runId = run.runId.ifBlank { run.archiveRunId }, ok = run.ok, content = run.content, error = run.error,
                reasoningContent = run.reasoningContent, contextSnapshot = AgentContextSnapshot.decode(run.contextSnapshotJson),
                operation = run.operation, rewriteTargetMessageId = run.rewriteTargetMessageId,
                transcript = legacyTranscript(run.transcriptJson, run.ok, run.content, run.reasoningContent),
            ),
            createdAt = run.createdAt,
            userImagePreviews = JSONArray(run.userImagePreviewsJson).let { previews ->
                buildList {
                    for (i in 0 until previews.length()) {
                        previews.optString(i).takeIf {
                            MediaArtifactStore.isMediaRef(it) || it.startsWith("data:image/") || it.startsWith("file://")
                        }?.let(::add)
                    }
                }
            },
            events = events.sortedBy { it.sortIndex }.mapNotNull { AgentEventJsonCodec.decode(it.eventJson) },
        )
    }.getOrNull()

    private fun legacyTranscript(raw: String, ok: Boolean, content: String, reasoning: String) =
        AgentConversationCodec.decodeTranscript(raw).ifEmpty {
            if (!ok || content.isBlank()) emptyList()
            else listOf(AgentModelClient.ConversationMessage(role = "assistant", content = content, reasoningContent = reasoning))
        }

    private fun compactArchiveEvents(events: List<AgentEvent>): List<AgentEvent> {
        val compacted = mutableListOf<AgentEvent>()
        events.forEach { rawEvent ->
            val event = rawEvent.recoveryProjection() ?: return@forEach
            val previous = compacted.lastOrNull()
            val merged = if (previous is AgentEvent.AssistantBlockDelta && event is AgentEvent.AssistantBlockDelta &&
                previous.round == event.round && previous.kind == event.kind && previous.index == event.index
            ) previous.copy(delta = previous.delta + event.delta, deltaChars = previous.deltaChars + event.deltaChars) else null
            if (merged != null) compacted[compacted.lastIndex] = merged else compacted += event
        }
        return compacted
    }

    companion object {
        private const val MAX_AGE_MS = 12L * 60L * 60L * 1000L
        private const val MAX_RECENT_ACKNOWLEDGEMENTS = 32
        @Volatile private var shared: RunJournal? = null

        fun get(context: Context): RunJournal {
            val app = context.applicationContext ?: context
            shared?.takeIf { it.appContext === app }?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.appContext === app } ?: RunJournal(app).also { shared = it }
            }
        }

        internal fun resetForTests() {
            synchronized(this) { shared = null }
        }
    }
}
