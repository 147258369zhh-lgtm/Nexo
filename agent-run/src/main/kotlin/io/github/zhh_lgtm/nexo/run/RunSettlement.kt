package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.CancellationException

/** Executor-side terminal policy. The session remains the sole owner of terminal claim and publication. */
object RunSettlement {
    private fun Throwable.rethrowStop() {
        if (this is CancellationException || this is RunStopSignal || this is InterruptedException) throw this
    }

    enum class Surface { CONVERSATION, AUXILIARY }

    data class Outcome<Result, Request, Response>(
        val result: Result,
        val completedRequest: Request? = null,
        val response: Response? = null,
        val shouldUpdateHost: Boolean = false,
    )

    fun <Result : Any, Request : Any, Response : Any> settle(
        surface: Surface,
        result: Result,
        response: Response?,
        isTerminal: () -> Boolean,
        terminalResult: () -> Result?,
        succeeded: (Result) -> Boolean,
        snapshotRequest: () -> Request,
        complete: (Result, (Result) -> Unit) -> Boolean,
        persist: (Request, Result) -> Unit,
        onPersistFailure: (Throwable) -> Unit,
        sealCheckpoint: () -> Unit = {},
        onSealFailure: (Throwable) -> Unit = {},
        cancelled: Boolean = false,
        archiveCancelled: (Result) -> Unit = {},
        onCancelArchiveFailure: (Throwable) -> Unit = {},
    ): Outcome<Result, Request, Response> {
        if (surface == Surface.CONVERSATION && cancelled && isTerminal()) {
            runCatching { archiveCancelled(result) }.onFailure { it.rethrowStop(); onCancelArchiveFailure(it) }
            return Outcome(result, shouldUpdateHost = true)
        }
        if (surface == Surface.AUXILIARY && isTerminal()) return Outcome(terminalResult() ?: result)

        val request = snapshotRequest()
        val committed = complete(result) { publishResult ->
            runCatching(sealCheckpoint).onFailure { it.rethrowStop(); onSealFailure(it) }
            runCatching { persist(request, publishResult) }.onFailure { it.rethrowStop(); onPersistFailure(it) }
        }
        return Outcome(
            result = terminalResult() ?: result,
            completedRequest = request.takeIf { committed },
            response = response.takeIf { committed && terminalResult()?.let(succeeded) == true },
            shouldUpdateHost = committed && surface == Surface.CONVERSATION,
        )
    }

    suspend fun <Result : Any, Request : Any, Response : Any> settleSuspend(
        surface: Surface,
        result: Result,
        response: Response?,
        isTerminal: () -> Boolean,
        terminalResult: () -> Result?,
        succeeded: (Result) -> Boolean,
        snapshotRequest: () -> Request,
        complete: suspend (Result, suspend (Result) -> Unit) -> Boolean,
        persist: suspend (Request, Result) -> Unit,
        onPersistFailure: (Throwable) -> Unit,
        sealCheckpoint: suspend () -> Unit = {},
        onSealFailure: (Throwable) -> Unit = {},
        cancelled: Boolean = false,
        archiveCancelled: suspend (Result) -> Unit = {},
        onCancelArchiveFailure: (Throwable) -> Unit = {},
    ): Outcome<Result, Request, Response> {
        if (surface == Surface.CONVERSATION && cancelled && isTerminal()) {
            runCatching { archiveCancelled(result) }.onFailure { it.rethrowStop(); onCancelArchiveFailure(it) }
            return Outcome(result, shouldUpdateHost = true)
        }
        if (surface == Surface.AUXILIARY && isTerminal()) return Outcome(terminalResult() ?: result)

        val request = snapshotRequest()
        val committed = complete(result) { publishResult ->
            runCatching { sealCheckpoint() }.onFailure { it.rethrowStop(); onSealFailure(it) }
            runCatching { persist(request, publishResult) }.onFailure { it.rethrowStop(); onPersistFailure(it) }
        }
        return Outcome(
            result = terminalResult() ?: result,
            completedRequest = request.takeIf { committed },
            response = response.takeIf { committed && terminalResult()?.let(succeeded) == true },
            shouldUpdateHost = committed && surface == Surface.CONVERSATION,
        )
    }
}
