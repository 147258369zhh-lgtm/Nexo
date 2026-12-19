package io.github.mangi.nexo.agent.runtime

/** Reconciles durable chat results with the runtime's active-run view before a conversation is changed. */
object ChatRunRecovery {
    data class Results<T>(val runs: List<T>, val known: Boolean)
    data class Snapshot<T, A>(val completed: List<T>, val active: A?, val terminalKnown: Boolean)

    /** A run may finish during the active query. A failed source still contributes its peers' known results. */
    inline fun <T, A : Any> snapshot(
        readResults: () -> Results<T>,
        readActive: () -> A?,
        stableRunId: (T) -> String,
        onInitialUnavailable: () -> Unit,
    ): Snapshot<T, A> {
        val first = readResults()
        if (!first.known) onInitialUnavailable()
        val active = readActive()
        val last = if (active != null) readResults() else first
        return Snapshot((first.runs + last.runs).associateBy(stableRunId).values.toList(), active, last.known)
    }

    data class Completed<C, T>(val result: T, val checkpoint: C?)
    data class Plan<C, T>(val completed: List<Completed<C, T>>, val reattach: List<C>, val interrupted: List<C>)

    /** Inputs belong to chat; the caller decodes and checks the originating handoff before supplying them. */
    fun <C, T> plan(
        checkpoints: List<C>, results: List<T>, activeRunIds: Set<String>?, terminalKnown: Boolean,
        localRunIds: Set<String>, checkpointId: (C) -> String, checkpointTime: (C) -> Long,
        resultId: (T) -> String, resultTime: (T) -> Long,
    ): Plan<C, T> {
        val byId = checkpoints.associateBy(checkpointId)
        val completed = results.filterNot { resultId(it) in localRunIds }.sortedBy(resultTime)
            .map { Completed(it, byId[resultId(it)]) }
        val finished = completed.mapTo(mutableSetOf()) { resultId(it.result) }
        val unresolved = byId.values.filterNot { checkpointId(it) in localRunIds || checkpointId(it) in finished }
            .sortedBy(checkpointTime)
        val reattach = if (activeRunIds == null) emptyList() else unresolved.filter { checkpointId(it) in activeRunIds }
        val interrupted = if (activeRunIds != null && terminalKnown) unresolved.filterNot { checkpointId(it) in activeRunIds } else emptyList()
        return Plan(completed, reattach, interrupted)
    }

    /** Acknowledgement and checkpoint removal are safe only after the chat save succeeds. */
    suspend fun settle(
        changed: Boolean, receipts: List<String>, interrupted: List<String>, save: suspend () -> Boolean,
        acknowledge: suspend (String) -> Boolean, remove: suspend (String) -> Unit, afterSave: suspend (Set<String>) -> Unit,
    ) {
        if ((!changed && receipts.isEmpty() && interrupted.isEmpty()) || !save()) return
        val acknowledged = receipts.filterTo(mutableSetOf()) { acknowledge(it) }
        interrupted.forEach { remove(it) }
        afterSave(acknowledged)
    }
}
