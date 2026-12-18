package io.github.zhh_lgtm.nexo.run

import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

/** Finish events follow execution time. The transcript receives settled outcomes in request order. */
object ParallelToolBatch {
    suspend fun <Call, Outcome : Any> execute(
        calls: List<Call>,
        onFinished: suspend (Outcome) -> Unit,
        onSettled: suspend (Outcome) -> Unit,
        executeCall: suspend (Call) -> Outcome,
    ): List<Outcome> {
        val completed = AtomicReferenceArray<Outcome?>(calls.size)
        var primaryFailure: Throwable? = null
        return try {
            withContext(Dispatchers.IO) {
                supervisorScope {
                    calls.mapIndexed { index, call ->
                        async {
                            val outcome = executeCall(call)
                            completed.set(index, outcome)
                            onFinished(outcome)
                            outcome
                        }
                    }.awaitAll()
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            // Never let a publication failure hide cancellation or an approval suspension.
            val settlementFailure = withContext(NonCancellable) {
                var first = primaryFailure
                for (index in calls.indices) {
                    val receipt = completed.get(index) ?: continue
                    try {
                        onSettled(receipt)
                    } catch (failure: Exception) {
                        if (first == null) first = failure
                        else if (first !== failure) first.addSuppressed(failure)
                    }
                }
                first
            }
            if (primaryFailure == null && settlementFailure != null) throw settlementFailure
        }
    }
}
