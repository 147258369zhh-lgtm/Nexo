package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException

/** Command errors can be encoded as CLI responses. Host control signals must reach the caller. */
inline fun <T> cliResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (failure: Exception) {
    if (failure is CancellationException || failure is InterruptedException ||
        failure is RunStopSignal || failure is RunSuspendedForApprovalException
    ) throw failure
    Result.failure(failure)
}
