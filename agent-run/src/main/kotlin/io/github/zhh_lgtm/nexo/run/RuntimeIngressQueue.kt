package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/** Serializes ingress commands and owns a queued request until it is handed to admission or abandoned. */
class RuntimeIngressQueue(private val executor: ExecutorService) {
    enum class StopPoint { BEFORE_ENQUEUE, AFTER_ENQUEUE }
    private enum class State { QUEUED, RUNNING, CANCELLED }

    private val queuedStarts = ConcurrentHashMap.newKeySet<Start>()
    @Volatile var isStopped = false
        private set

    fun submitStart(
        closeRequest: () -> Unit,
        onStopped: (StopPoint) -> Unit,
        onFailed: (Exception) -> Unit,
        admit: () -> Unit,
    ) {
        if (isStopped) {
            closeRequest()
            onStopped(StopPoint.BEFORE_ENQUEUE)
            return
        }
        val task = Start(closeRequest, onStopped, onFailed, admit)
        queuedStarts += task
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            queuedStarts -= task
            task.cancelQueued()
        }
    }

    /** Callers retain the suspension until admission actually completes, including on shutdown. */
    suspend fun awaitAdmission(admit: () -> Boolean): Boolean {
        val result = kotlinx.coroutines.CompletableDeferred<Boolean>()
        submitStart(
            closeRequest = {},
            onStopped = { result.complete(false) },
            onFailed = { result.completeExceptionally(it) },
        ) { result.complete(admit()) }
        return result.await()
    }

    fun dispatch(
        onRejected: () -> Unit,
        onDispatchRejected: () -> Unit,
        onFailed: (Exception) -> Unit,
        operation: () -> Unit,
    ) {
        try {
            executor.execute {
                if (isStopped) {
                    onRejected()
                    return@execute
                }
                try {
                    operation()
                } catch (failure: Exception) {
                    onFailed(failure)
                }
            }
        } catch (_: RejectedExecutionException) {
            onRejected()
            onDispatchRejected()
        }
    }

    fun shutdown() {
        isStopped = true
        executor.shutdownNow()
        queuedStarts.toList().forEach(Start::cancelQueued)
    }

    private inner class Start(
        private val closeRequest: () -> Unit,
        private val onStopped: (StopPoint) -> Unit,
        private val onFailed: (Exception) -> Unit,
        private val admit: () -> Unit,
    ) : Runnable {
        private val gate = Any()
        private var state = State.QUEUED

        override fun run() {
            synchronized(gate) {
                if (state != State.QUEUED) return
                state = State.RUNNING
            }
            try {
                if (isStopped) {
                    closeRequest()
                    onStopped(StopPoint.AFTER_ENQUEUE)
                    return
                }
                admit()
            } catch (failure: Exception) {
                closeRequest()
                onFailed(failure)
            } finally {
                queuedStarts -= this
            }
        }

        fun cancelQueued() {
            synchronized(gate) {
                if (state != State.QUEUED) return
                state = State.CANCELLED
            }
            closeRequest()
            onStopped(StopPoint.AFTER_ENQUEUE)
        }
    }
}
