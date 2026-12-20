package io.github.mangi.nexo.agent.runtime

import android.content.Context
import androidx.annotation.VisibleForTesting
import io.github.zhh_lgtm.nexo.application.api.ReplayVerdict
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentToolBatchRecovery
import io.github.mangi.nexo.data.db.RuntimeArchiveEventEntity
import io.github.mangi.nexo.data.db.RuntimeArchiveRunEntity
import io.github.mangi.nexo.data.db.RuntimeArchiveRunWithEvents
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.storage.MediaArtifactStore
import io.github.mangi.nexo.storage.NexoRunDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * Single-truth durable persistence journal for Nexo runs, backed exclusively by `nexo_run.db`
 * (`NexoExecutionStore` ledger tables + `NexoRunDatabase.runtimeRunDao()`).
 *
 * Replaces all legacy shadow `.jsonl` recorders and unifies checkpoints, terminal outbox results,
 * external archives, and 0-thread `WAITING_FOR_APPROVAL` suspension checkpoints under suspend I/O.
 */
class RunJournal private constructor(context: Context) : RuntimeJournalStore(
    context,
    executionStore = { NexoExecutionStore.get(context) },
    runtimeDao = { NexoRunDatabase.get(context).runtimeRunDao() },
) {

    suspend fun listInFlight(verdictFor: (String) -> ReplayVerdict): List<AgentRunCheckpoint> = withContext(Dispatchers.IO) {
        runtimeDao().inFlightRuns().map { stored ->
            AgentRunCheckpoint(
                runId = stored.run.runId,
                ownerInstanceId = stored.run.ownerInstanceId,
                contextSnapshot = AgentContextSnapshot.decode(stored.run.contextSnapshotJson),
                operation = stored.run.operation,
                rewriteTargetMessageId = stored.run.rewriteTargetMessageId,
                transcript = AgentToolBatchRecovery.completeInterrupted(
                    AgentConversationCodec.decodeTranscript(stored.run.transcriptJson), verdictFor,
                ),
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = stored.run.handoffId,
                    source = stored.run.handoffSource,
                    payload = stored.run.handoffPayload,
                    dismissEntrySurfaceOnForegroundOperation = stored.run.dismissEntrySurface,
                ),
                events = mergeAdjacentDeltas(stored.events.sortedBy { it.sortIndex }.mapNotNull { AgentEventJsonCodec.decode(it.eventJson) }),
                createdAt = stored.run.createdAt,
                updatedAt = stored.run.updatedAt,
            )
        }
    }

    // --- External Run Archives ---

    internal suspend fun addArchive(run: AgentRunArchiveStore.ArchivedRun) = withContext(Dispatchers.IO) {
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

    internal suspend fun listArchives(): List<AgentRunArchiveStore.ArchivedRun> = withContext(Dispatchers.IO) {
        runtimeDao().archivedRuns().mapNotNull { it.toArchiveDomain() }
    }

    internal suspend fun removeArchive(runId: String) {
        if (runId.isBlank()) return
        withContext(Dispatchers.IO) { runtimeDao().deleteArchivedRun(runId) }
    }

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
            else listOf(ConversationMessage(role = "assistant", content = content, reasoningContent = reasoning))
        }

    private fun compactArchiveEvents(events: List<AgentEvent>): List<AgentEvent> =
        mergeAdjacentDeltas(events.mapNotNull { it.recoveryProjection() })

    private fun mergeAdjacentDeltas(events: List<AgentEvent>): List<AgentEvent> {
        val compacted = mutableListOf<AgentEvent>()
        events.forEach { event ->
            val previous = compacted.lastOrNull()
            val merged = if (previous is AgentEvent.AssistantBlockDelta && event is AgentEvent.AssistantBlockDelta &&
                previous.round == event.round && previous.kind == event.kind && previous.index == event.index
            ) previous.copy(delta = previous.delta + event.delta, deltaChars = previous.deltaChars + event.deltaChars) else null
            if (merged != null) compacted[compacted.lastIndex] = merged else compacted += event
        }
        return compacted
    }

    companion object {
        @Volatile private var shared: RunJournal? = null

        fun get(context: Context): RunJournal {
            val app = context.applicationContext ?: context
            shared?.takeIf { it.appContext === app }?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.appContext === app } ?: RunJournal(app).also { shared = it }
            }
        }

        @VisibleForTesting
        fun resetForTests() {
            synchronized(this) { shared = null }
        }
    }
}
