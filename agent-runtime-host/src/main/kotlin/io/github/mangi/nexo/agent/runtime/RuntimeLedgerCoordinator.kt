package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.IBinder
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.run.RuntimeIngressQueue

/** An external bind may reconcile abandoned runs. Only initial in-process recovery restores decisions. */
class RuntimeLedgerCoordinator<R : RuntimeRunHandle<*>>(
    private val runs: RuntimeRunRegistry<R>,
    private val reconcile: (Context, Long, Set<RunId>) -> Unit,
) {
    fun reconcileAbandoned(context: Context) {
        runs.reconcileLedger { activeRoots -> reconcile(context, System.currentTimeMillis(), activeRoots) }
    }

    fun findLive(canonicalId: RunId, rawRunId: String): R? =
        runs.get(rawRunId) ?: runs.all().firstOrNull { NexoRunMapper.canonicalRunId(it.runId) == canonicalId }

    suspend fun restore(
        context: Context,
        restoreBound: suspend (Context, suspend (IBinder, AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean) -> Unit,
        active: () -> RuntimeRecoveryTarget?,
    ) {
        reconcileAbandoned(context)
        restoreBound(context) { binder, payload -> active()?.dispatchBound(binder, payload) ?: false }
    }
}

class RuntimeRecoveryTarget(
    private val binder: IBinder,
    private val ingress: RuntimeIngressQueue,
    private val dispatch: suspend (AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean,
) {
    internal suspend fun dispatchBound(source: IBinder, payload: AgentRuntimeWire.ApprovalDecisionPayload): Boolean {
        if (source != binder) return false
        // Wait behind onCreate's reconciliation, outside its single-thread executor.
        if (!ingress.awaitAdmission { !ingress.isStopped }) return false
        return dispatch(payload)
    }
}
