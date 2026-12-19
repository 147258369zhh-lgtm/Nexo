package io.github.mangi.nexo.fork.meeting

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

enum class MeetingTurnOutcome { REJECTED, HANDLED, PARTIAL, SUCCEEDED }

data class PlanStepResult(val content: String, val error: String? = null) {
    val succeeded get() = error == null && content.isNotBlank()
}

object MeetingPlanScheduler {
    suspend fun <T> execute(
        plan: Map<String, List<String>>,
        maxParallel: Int,
        run: suspend (String, Map<String, T>) -> T,
    ): List<T> = coroutineScope {
        check(validDependencies(plan)) { "Invalid meeting dependencies" }
        val permits = Semaphore(maxParallel.coerceAtLeast(1))
        // Register the full DAG before starting any node. A cancelled worker must settle its
        // own result immediately, including when an unrelated earlier sibling is still running.
        val results = linkedMapOf<String, Deferred<T>>()
        plan.forEach { (name, dependencies) ->
            results[name] = async(start = CoroutineStart.LAZY) {
                val inputs = dependencies.associateWith { results.getValue(it).await() }
                permits.withPermit { run(name, inputs) }
            }
        }
        results.values.awaitAll()
    }

    fun validDependencies(pending: Map<String, List<String>>): Boolean {
        if (pending.values.any { dependencies -> dependencies.distinct().size != dependencies.size || dependencies.any { it !in pending } }) return false
        val done = mutableSetOf<String>()
        while (done.size < pending.size) {
            val ready = pending.filter { (name, dependencies) -> name !in done && dependencies.all { it in done } }.keys
            if (ready.isEmpty()) return false
            done.addAll(ready)
        }
        return true
    }
    fun ready(pending: Map<String, List<String>>, completed: Map<String, PlanStepResult>): List<String> =
        pending.filterValues { dependencies -> dependencies.all(completed::containsKey) }.keys.toList()

    fun inputs(dependencies: List<String>, completed: Map<String, PlanStepResult>): Map<String, String>? {
        val selected = dependencies.associateWith { completed[it] ?: return null }
        return if (selected.values.any { !it.succeeded }) null else selected.mapValues { it.value.content }
    }

    fun outcome(results: Collection<PlanStepResult>, hostSucceeded: Boolean): MeetingTurnOutcome = when {
        results.none { it.succeeded } -> MeetingTurnOutcome.HANDLED
        hostSucceeded && results.all { it.succeeded } -> MeetingTurnOutcome.SUCCEEDED
        else -> MeetingTurnOutcome.PARTIAL
    }
}
