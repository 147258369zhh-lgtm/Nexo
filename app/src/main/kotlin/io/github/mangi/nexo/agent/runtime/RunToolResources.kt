package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException

/** Owns partial router construction as well as the fully assembled executor. */
internal class RunToolResources : AutoCloseable {
    private val resources = ArrayDeque<AutoCloseable>()

    fun retain(resource: AutoCloseable) = resources.addFirst(resource)

    fun replaceLocalExecutor(router: AutoCloseable) {
        resources.removeFirst()
        retain(router)
    }

    fun retainAll(vararg handles: AutoCloseable?) {
        handles.filterNotNull().forEach(resources::addLast)
    }

    suspend fun cleanup(vararg actions: suspend () -> Unit): Exception? {
        var stopped: Exception? = null
        actions.forEach { action ->
            try {
                action()
            } catch (failure: Exception) {
                if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException) {
                    if (stopped == null) stopped = failure else stopped?.addSuppressed(failure)
                } else {
                    AndroidAgentLogger.warn("Run cleanup failed: ${failure.javaClass.simpleName}")
                }
            }
        }
        return stopped
    }

    override fun close() {
        var stopped: Exception? = null
        while (resources.isNotEmpty()) {
            try {
                resources.removeFirst().close()
            } catch (failure: Exception) {
                if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException) {
                    if (stopped == null) stopped = failure else stopped.addSuppressed(failure)
                } else {
                    AndroidAgentLogger.warn("Run resource cleanup failed: ${failure.javaClass.simpleName}")
                }
            }
        }
        stopped?.let { throw it }
    }
}
