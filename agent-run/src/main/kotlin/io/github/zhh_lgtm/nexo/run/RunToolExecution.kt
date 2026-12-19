package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import kotlinx.coroutines.CancellationException

/** Executes batches already classified by ToolBatchDispatch. Only child agents take both permits. */
class RunToolExecution<Call, Receipt : Any>(
    private val budget: RunBudgetGuard,
    private val round: RunModelRound,
    private val childLimit: Int,
    private val host: Host<Call, Receipt>,
    private val global: SubagentConcurrencyGate = SubagentConcurrencyGate.shared,
) {
    interface Host<Call, Receipt> {
        suspend fun awaitIfPaused()
        fun checkActive()
        val cancelled: Boolean
        fun started(call: Call)
        fun queued(call: Call, limit: Int, position: Int)
        fun admitted(call: Call, waitedMillis: Long)
        suspend fun invoke(call: Call): Receipt
        fun failed(call: Call, failure: Exception): Receipt
        fun cancelled(call: Call, subagent: Boolean): Receipt
        fun finished(receipt: Receipt)
    }

    // Single child calls already passed the serial budget and effect checks.
    suspend fun executeChild(call: Call): Receipt = global.withPermitSuspend(
        checkActive = host::checkActive,
        onQueued = { host.queued(call, global.limit(), it) },
        onAdmitted = { host.admitted(call, it) },
    ) { host.invoke(call) }

    suspend fun executeParallel(
        calls: List<Call>,
        subagents: Boolean,
        settle: suspend (Receipt) -> Unit,
    ): List<Receipt> {
        host.awaitIfPaused()
        budget.reserveToolCalls(calls.size)
        if (subagents && calls.isNotEmpty()) round.localEffectStarted()
        calls.forEach(host::started)
        val gate = if (subagents) RunSubagentGate(childLimit) else null
        val receipts = ParallelToolBatch.execute(calls, { host.finished(it) }, settle) { call ->
            try {
                when {
                    gate != null -> gate.withPermit(
                        onQueued = { host.queued(call, gate.limit, it) },
                        onAdmitted = { host.admitted(call, it) },
                    ) { executeChild(call) }
                    host.cancelled -> host.cancelled(call, false)
                    else -> host.invoke(call)
                }
            } catch (suspended: RunSuspendedForApprovalException) {
                throw suspended
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is RunStopSignal || failure is InterruptedException) throw failure
                if (host.cancelled) host.cancelled(call, subagents) else host.failed(call, failure)
            }
        }
        host.awaitIfPaused()
        return receipts
    }
}
