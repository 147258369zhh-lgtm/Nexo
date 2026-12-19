package io.github.mangi.nexo.agent.runtime

import android.content.Context
import java.util.Collections

/**
 * Process-persistent archive for externally initiated runs that should later be
 * mirrored into the module's own chat history.
 * 统一委托给单事实源 [RunJournal]（`nexo_run.db`），全 suspend，零 `runBlocking`。
 */
object AgentRunArchiveStore {

    fun createEventBuffer(handoff: AgentRuntimeWire.EntryHandoff?): MutableList<AgentEvent>? {
        if (handoff == null || AgentExternalArchivePayload.from(handoff.payload) == null) return null
        return Collections.synchronizedList(mutableListOf())
    }

    fun record(events: MutableList<AgentEvent>?, event: AgentEvent) {
        // Do not retain live-only Subagent/GUI progress until the whole run settles.
        if (events != null) event.recoveryProjection()?.let(events::add)
    }

    fun snapshot(events: MutableList<AgentEvent>?): List<AgentEvent> =
        if (events == null) emptyList() else synchronized(events) { events.toList() }

    data class ArchivedRun(
        val handoff: AgentRuntimeWire.EntryHandoff,
        val events: List<AgentEvent>,
        val result: AgentRuntimeWire.RunResult,
        val createdAt: Long,
        val userImagePreviews: List<String> = emptyList(),
    )

    suspend fun add(context: Context, run: ArchivedRun) = RunJournal.get(context).addArchive(run)

    suspend fun list(context: Context): List<ArchivedRun> = RunJournal.get(context).listArchives()

    suspend fun remove(context: Context, runId: String) = RunJournal.get(context).removeArchive(runId)
}
