package io.github.mangi.nexo.agent.runtime

import android.content.Context
import android.os.Messenger
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.ApprovalCancellation
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** The ledger decides whether a suspension is still live. Cached requests only supply its inputs. */
class RuntimeApprovalSuspensions(
    internal val oauthRuntimeConfigFor: suspend (String, String, String) -> ModelConfig?,
    internal val requests: ConcurrentHashMap<String, AgentRuntimeWire.RunRequest> = ConcurrentHashMap(),
    internal val replies: ConcurrentHashMap<String, Messenger> = ConcurrentHashMap(),
) {

    suspend fun publish(
        context: Context,
        snapshot: AgentRuntimeWire.RunRequest,
        approvalId: String?,
        reply: Messenger?,
        isStopped: () -> Boolean = { false },
        dispatch: suspend (AgentRuntimeWire.ApprovalDecisionPayload) -> Boolean,
    ) {
        val canonical = NexoRunMapper.canonicalRunId(snapshot.runId)
        // The ledger is already waiting and the slot may already have stopped the service.
        // Finish only publication after cancellation. Never replay a decision in this context.
        val caller = currentCoroutineContext()
        val waiting = withContext(NonCancellable) {
            withContext(Dispatchers.IO) {
                persist(context, snapshot, reply) { caller.isActive && !isStopped() }
            }
        }
        caller.ensureActive()
        if (!waiting || isStopped()) return
        val id = approvalId ?: return
        val item = PendingApprovalInboxRepository(context).find(id) ?: return
        if (NexoRunMapper.canonicalRunId(item.runId) != canonical) return
        val approved = when (item.status) {
            PendingApprovalStatus.APPROVED_ONCE, PendingApprovalStatus.APPROVED_RUN -> true
            PendingApprovalStatus.REJECTED -> false
            PendingApprovalStatus.CANCELLED -> {
                cancel(context, snapshot.runId)
                return
            }
            else -> return
        }
        caller.ensureActive()
        if (isStopped()) return
        dispatch(AgentRuntimeWire.ApprovalDecisionPayload(
            item.runId, id, approved, item.grantScope ?: ApprovalGrantScope.ONCE,
        ))
    }

    private suspend fun persist(
        context: Context,
        snapshot: AgentRuntimeWire.RunRequest,
        reply: Messenger?,
        active: () -> Boolean,
    ): Boolean {
        val canonical = NexoRunMapper.canonicalRunId(snapshot.runId)
        val journal = RunJournal.get(context)
        if (journal.findRun(canonical)?.state != RunState.WAITING_FOR_APPROVAL) return false
        // A user may click as soon as the inbox row becomes visible. Install the return route
        // before publishing either snapshot. Re-check after the file write for cross-process races.
        if (reply != null && active()) {
            replies[snapshot.runId] = reply
            replies[canonical.value] = reply
            snapshot.resumedFromRunId?.let { replies[it] = reply }
        }
        val saved = SuspendedRunRequestStore.save(context, snapshot)
        requests[snapshot.runId] = snapshot
        requests[canonical.value] = snapshot
        val current = journal.findRun(canonical)
        val state = current?.state
        if (!active()) {
            if (reply != null) {
                replies.remove(snapshot.runId, reply)
                replies.remove(canonical.value, reply)
                snapshot.resumedFromRunId?.let { replies.remove(it, reply) }
            }
            if (saved) {
                requests.remove(snapshot.runId, snapshot)
                requests.remove(canonical.value, snapshot)
            }
        }
        if (state != RunState.WAITING_FOR_APPROVAL) {
            // A concurrent claim detached the reply. Its failed handoff keeps disk evidence.
            val admissionFailure = current != null && state == RunState.FAILED &&
                journal.timeline(canonical, current.lastSequence - 1, 1).singleOrNull()?.fact?.errorCode ==
                "APPROVAL_ADMISSION_FAILED"
            if (state == RunState.RUNNING || admissionFailure) {
                requests.remove(snapshot.runId, snapshot)
                requests.remove(canonical.value, snapshot)
            } else {
                evict(context, snapshot.runId)
            }
            return false
        }
        return true
    }

    suspend fun cancel(context: Context, raw: String): ApprovalCancellation = withContext(Dispatchers.IO) {
        val canonical = NexoRunMapper.canonicalRunId(raw)
        val ledger = NexoExecutionStore.get(context)
        var result = ledger.cancelApprovalWait(canonical, System.currentTimeMillis())
        if (result == ApprovalCancellation.Transferred) return@withContext result
        val ids = linkedSetOf(raw, canonical.value)
        if (result is ApprovalCancellation.Cancelled) {
            result.owners.forEach { owner ->
                ids.add(owner.value)
                val saved = requests[owner.value] ?: SuspendedRunRequestStore.load(context, owner.value)
                saved?.let { ids.add(it.runId) }
            }
        }
        val inbox = PendingApprovalInboxRepository(context)
        for (id in ids) {
            OtpPlaceholderVault.Default.clearRun(id)
            RunSessionApprovalGrants.clearRun(id)
            inbox.cancelForRun(id)
            if (result is ApprovalCancellation.Cancelled) {
                evict(context, id)
                RecoveredRunInputStore.finish(ledger.writableDatabase, id, false)
            }
        }
        // A live run can commit its suspension while the inbox cancellation is being written.
        if (result == ApprovalCancellation.NotWaiting) {
            result = ledger.cancelApprovalWait(canonical, System.currentTimeMillis())
            if (result is ApprovalCancellation.Cancelled) {
                result.owners.forEach { owner ->
                    evict(context, owner.value)
                    RecoveredRunInputStore.finish(ledger.writableDatabase, owner.value, false)
                }
            }
        }
        result
    }

    private fun evict(context: Context, id: String) {
        val canonical = NexoRunMapper.canonicalRunId(id).value
        val cached = requests.remove(canonical) ?: requests.remove(id)
        replies.remove(canonical)
        replies.remove(id)
        if (cached != null) {
            requests.remove(cached.runId, cached)
            replies.remove(cached.runId)
            cached.resumedFromRunId?.let(replies::remove)
        }
        try {
            SuspendedRunRequestStore.delete(context, id)
            if (id != canonical) SuspendedRunRequestStore.delete(context, canonical)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AndroidAgentLogger.warn("Suspension cleanup failed: " + error.javaClass.simpleName)
        }
    }
}
