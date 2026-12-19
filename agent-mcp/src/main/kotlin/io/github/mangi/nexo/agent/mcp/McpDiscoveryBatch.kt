package io.github.mangi.nexo.agent.mcp

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Bound preparation concurrency and isolate a broken host, without swallowing run cancellation. */
suspend fun <T, R> discoverMcpBatch(
    values: List<T>,
    onHostFailure: (Exception) -> Unit = {},
    operation: suspend (T) -> R,
): List<R?> {
    val invocation = RunExecutionScope.current() ?: kotlin.coroutines.EmptyCoroutineContext
    return coroutineScope {
        val slots = Semaphore(2)
        values.map { value ->
            async(Dispatchers.IO + invocation) {
                slots.withPermit {
                    try {
                        operation(value)
                    } catch (failure: Exception) {
                        if (failure is CancellationException || failure is RunStopSignal) throw failure
                        RunExecutionScope.current()?.throwIfStopped()
                        onHostFailure(failure)
                        null
                    }
                }
            }
        }.awaitAll()
    }
}
