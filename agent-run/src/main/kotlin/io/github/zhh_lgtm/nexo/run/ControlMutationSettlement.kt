package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Orders an authorized setting mutation and its audit without knowing the host's data or permission types. */
object ControlMutationSettlement {
    enum class Phase { APPLIED, NO_CHANGE, FAILED, UNCERTAIN }

    data class DurableRecord<Snapshot : Any>(
        val auditId: String,
        val phase: Phase,
        val observed: Snapshot?,
        val failure: Throwable? = null,
    )

    fun interface ResultDecoration<Result, Snapshot> {
        fun addSnapshots(result: Result, before: Snapshot?, after: Snapshot?)
    }

    suspend fun <Snapshot : Any, Result : Any> execute(
        durable: Boolean,
        reversible: Boolean,
        requireLiveGrant: () -> Unit,
        requireUnchangedApproval: suspend () -> Unit,
        snapshot: suspend () -> Snapshot?,
        appendPending: (Snapshot?) -> String,
        effect: suspend () -> Result,
        normalizeResult: (Result) -> Unit,
        decoration: ResultDecoration<Result, Snapshot>,
        skipChange: suspend (Result) -> Boolean,
        equalSnapshots: (Snapshot, Snapshot) -> Boolean,
        settle: (DurableRecord<Snapshot>) -> Unit,
        appendAudit: suspend (before: Snapshot?, after: Snapshot?, failure: Throwable?) -> String?,
        addAuditResult: (Result, auditId: String, changed: Boolean?) -> Unit,
    ): Result {
        var pendingId: String? = null
        var executionEntered = false
        try {
            requireLiveGrant()
            val before = snapshot()
            if (durable) {
                check(!reversible || before != null) { "SETTINGS_SNAPSHOT_UNAVAILABLE" }
                pendingId = appendPending(before)
            }
            requireLiveGrant()
            requireUnchangedApproval()
            executionEntered = true
            val result = effect()
            normalizeResult(result)
            val after = snapshot()
            decoration.addSnapshots(result, before, after)
            if (durable) {
                check(!reversible || after != null) { "SETTINGS_RESULT_UNVERIFIED" }
                val skipped = skipChange(result)
                val changed = !skipped && (before == null || after == null || !equalSnapshots(before, after))
                withContext(NonCancellable) {
                    settle(DurableRecord(checkNotNull(pendingId), if (changed) Phase.APPLIED else Phase.NO_CHANGE,
                        after.takeUnless { skipped }))
                }
                addAuditResult(result, checkNotNull(pendingId), changed)
            } else appendAudit(before, after, null)?.let { addAuditResult(result, it, null) }
            return result
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                if (pendingId != null) {
                    val observed = runCatching { snapshot() }
                        .onFailure { if (it !== failure) failure.addSuppressed(it) }.getOrNull()
                    runCatching {
                        settle(DurableRecord(pendingId, if (executionEntered) Phase.UNCERTAIN else Phase.FAILED,
                            observed, failure))
                    }.onFailure { if (it !== failure) failure.addSuppressed(it) }
                } else {
                    runCatching { appendAudit(null, null, failure) }
                        .onFailure { if (it !== failure) failure.addSuppressed(it) }
                }
            }
            throw failure
        }
    }
}
