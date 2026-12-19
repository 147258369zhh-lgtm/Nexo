package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.matchesDecision
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A continuation has its own execution ID but retains the original media request and idempotency key. */
class DirectMediaApproval private constructor(
    context: Context,
    private val origin: RunId,
    private val continuation: RunId,
    private val ticket: PendingApprovalItem,
) {
    private val journal = RunJournal.get(context)

    fun validAt(now: Long): Boolean {
        val decidedAt = ticket.decidedAtMs ?: return false
        return now in decidedAt until ticket.expiresAtMs
    }

    fun deadline(runDeadline: Long): Long = minOf(runDeadline, ticket.expiresAtMs)

    suspend fun command(request: AgentRuntimeWire.RunRequest): RuntimeDirectMediaActions.Command {
        check(validAt(System.currentTimeMillis())) { "GRANT_EXPIRED" }
        check(NexoRunMapper.canonicalRunId(request.runId) == continuation)
        check(request.resumedFromRunId == origin.value && request.handoff?.id == origin.value)
        val owner = NexoRunMapper.canonicalRunId(ticket.runId)
        val checkpoint = JSONObject(checkNotNull(journal.loadCheckpoint(owner)).payload)
        return DirectMediaCheckpoint.validatedCommand(request, ticket, checkpoint)
    }

    suspend fun suspendAgain(gateway: AndroidRunGateway, pending: PendingApprovalRequest) = withContext(NonCancellable) {
        check(pending.runId == continuation)
        journal.commitApprovalSuspended(origin, pending)
        gateway.onApprovalSuspended(origin, pending)
    }

    suspend fun finish(
        gateway: AndroidRunGateway,
        state: RunState,
        type: RunEventType,
        errorCode: String?,
    ) = withContext(NonCancellable) {
        val event = journal.commitLinkedTerminal(origin, state, continuation.value, errorCode)
        if (event != null) {
            gateway.onLiveEvent(
                origin, state, type, JSONObject().put("resumed_run_id", continuation.value).toString(),
            )
        }
    }

    companion object {
        suspend fun verifyOwner(
            context: Context,
            request: AgentRuntimeWire.RunRequest,
            continuation: RunId,
        ): DirectMediaApproval? {
            val originalId = request.resumedFromRunId ?: return null
            val origin = NexoRunMapper.canonicalRunId(originalId)
            check(origin != continuation && request.handoff?.id == originalId && originalId == origin.value)
            check(continuation == NexoRunMapper.canonicalRunId(request.runId))
            val journal = RunJournal.get(context)
            val root = checkNotNull(journal.findRun(origin))
            check(root.state == RunState.RUNNING && root.request.sessionId == NexoRunMapper.fromLegacy(request).request.sessionId)
            val fact = journal.timeline(origin, root.lastSequence - 1, limit = 1).single().fact
            check(fact.type == RunEventType.RUN_RESUMED && fact.key.startsWith("approval:resume:"))
            val id = fact.key.removePrefix("approval:resume:")
            val ticket = checkNotNull(PendingApprovalInboxRepository(context).find(id))
            val scope = checkNotNull(ticket.grantScope)
            check(fact.toolName == ticket.toolName &&
                fact.payloadRef == "nexo-approval://$id:${scope.wireValue}/${continuation.value}")
            val suffix = "-resume-$id"
            check(request.runId.endsWith(suffix))
            val parent = NexoRunMapper.canonicalRunId(request.runId.removeSuffix(suffix))
            check(ticket.matchesDecision(parent, approved = true, scope = scope))
            return DirectMediaApproval(context, origin, continuation, ticket)
        }
    }
}
