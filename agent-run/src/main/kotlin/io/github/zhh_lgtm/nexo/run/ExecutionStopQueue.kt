package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Runs accepted stop callbacks serially so service coroutine cancellation cannot interrupt cleanup. */
class ExecutionStopQueue(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nexo-execution-stop").apply { isDaemon = true }
    },
    private val onFailure: (Exception) -> Unit,
) {
    fun submit(callbacks: List<() -> Unit>, afterStop: () -> Unit = {}) {
        executor.execute {
            callbacks.forEach { callback ->
                try {
                    callback()
                } catch (failure: Exception) {
                    onFailure(failure)
                }
            }
            afterStop()
        }
    }

    fun close(callbacks: List<() -> Unit>) {
        submit(callbacks)
        executor.shutdown()
    }
}
