package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunEventCoalescer
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.GuiControlStatus
import io.github.mangi.nexo.fork.diagnostics.RuntimeDebugTrace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** UI 订阅的生命周期和事件缓冲；所有方法在主线程调用，执行事实仍由 Runtime 持有。 */
internal class AgentRunStore(
    private val scope: CoroutineScope,
    private val onEvent: (String, AgentEvent) -> Unit,
) {
    private class Entry(val conversationId: String, val observed: Boolean) {
        var job: Job? = null
        var flushJob: Job? = null
        var awaitingFirstDelta: AgentEvent.AssistantBlockStart? = null
        var stopRequested = false
        var stoppedByUser = false
        var settling = false
        var guiStatus: GuiControlStatus? = null
        var runPhase: AgentRuntimeWire.RunPhase = AgentRuntimeWire.RunPhase.Running
        var localCancellation: (() -> Unit)? = null
    }

    private val entries = linkedMapOf<String, Entry>()
    private val coalescer = AgentRunEventCoalescer()
    private var phaseRevision by mutableIntStateOf(0)

    val observedRunIds: Set<String>
        get() = entries.filterValues { it.observed }.keys.toSet()

    val hasActiveRuns: Boolean get() = entries.values.any { it.observed }

    fun activeRunId(conversationId: String?): String? = entries.entries.firstOrNull {
        it.value.observed && it.value.conversationId == conversationId
    }?.key

    fun conversationId(runId: String): String? = entries[runId]?.conversationId

    fun register(runId: String, conversationId: String, observed: Boolean = true): Boolean {
        if (runId in entries || observed && activeRunId(conversationId) != null) return false
        entries[runId] = Entry(conversationId, observed)
        phaseRevision++
        return true
    }

    fun observe(runId: String, job: Job) {
        val entry = checkNotNull(entries[runId])
        check(entry.observed && entry.job == null)
        entry.job = job
    }

    fun requestStop(runId: String, byUser: Boolean = false): Boolean {
        val entry = entries[runId] ?: return false
        entry.stoppedByUser = entry.stoppedByUser || byUser
        if (entry.stopRequested) return false
        entry.stopRequested = true
        entry.localCancellation?.invoke()
        return true
    }

    fun registerLocalCancellation(runId: String, cancel: () -> Unit) {
        val entry = entries[runId]
        if (entry == null || entry.stopRequested) {
            cancel()
        } else {
            entry.localCancellation = cancel
        }
    }

    fun isStopRequested(runId: String): Boolean = entries[runId]?.stopRequested == true

    fun wasStoppedByUser(runId: String): Boolean = entries[runId]?.stoppedByUser == true

    fun beginSettlement(runId: String): Boolean {
        val entry = entries[runId] ?: return false
        if (entry.settling) return false
        entry.settling = true
        entry.guiStatus = null
        return true
    }

    fun guiStatus(conversationId: String): GuiControlStatus? =
        activeRunId(conversationId)?.let(entries::get)?.guiStatus

    fun runPhase(conversationId: String?): AgentRuntimeWire.RunPhase? {
        @Suppress("UNUSED_VARIABLE")
        val tick = phaseRevision
        return activeRunId(conversationId)?.let(entries::get)?.runPhase
    }

    fun updateRunPhases(runs: List<AgentRuntimeWire.ActiveRunSnapshot>) {
        var changed = false
        runs.forEach { snapshot ->
            val entry = entries[snapshot.runId]
            if (entry != null && entry.runPhase != snapshot.phase) {
                entry.runPhase = snapshot.phase
                changed = true
            }
        }
        if (changed) phaseRevision++
    }

    fun updateGuiStatus(runId: String, status: GuiControlStatus) {
        entries[runId]?.guiStatus = status
    }

    fun enqueue(runId: String, event: AgentEvent) {
        val entry = entries[runId] ?: return
        if (entry.settling) return
        RuntimeDebugTrace.agentEvent(event)
        if (event is AgentEvent.AssistantBlockDelta) {
            if (event.kind == AgentEvent.AssistantBlockKind.TOOL_CALL || event.delta.isEmpty()) return
            val start = entry.awaitingFirstDelta
            if (start != null && start.round == event.round && start.kind == event.kind && start.index == event.index) {
                entry.awaitingFirstDelta = null
                flush(runId)
                onEvent(runId, event)
                return
            }
            coalescer.append(runId, event)?.let { onEvent(runId, it) }
            if (entry.flushJob?.isActive != true) {
                entry.flushJob = scope.launch {
                    delay(STREAM_UI_UPDATE_INTERVAL_MS)
                    entry.flushJob = null
                    flush(runId)
                }
            }
        } else {
            flush(runId)
            when (event) {
                is AgentEvent.AssistantBlockStart -> entry.awaitingFirstDelta = event.takeUnless {
                    it.kind == AgentEvent.AssistantBlockKind.TOOL_CALL
                }
                is AgentEvent.AssistantBlockEnd -> entry.awaitingFirstDelta = null
                else -> Unit
            }
            onEvent(runId, event)
        }
    }

    fun flush(runId: String) {
        val entry = entries[runId] ?: return
        entry.flushJob?.cancel()
        entry.flushJob = null
        coalescer.flush(runId)?.let { onEvent(runId, it) }
    }

    fun remove(runId: String) {
        entries.remove(runId)?.let { entry ->
            entry.flushJob?.cancel()
            phaseRevision++
        }
        coalescer.flush(runId)
    }

    private companion object {
        const val STREAM_UI_UPDATE_INTERVAL_MS = 80L
    }
}
