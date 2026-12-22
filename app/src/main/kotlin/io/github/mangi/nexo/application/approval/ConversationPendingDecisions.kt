package io.github.mangi.nexo.application.approval

import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** A conversation-scoped view over the existing approval inbox and live input handles. */
internal data class ConversationPendingDecisions(
    val inputs: List<RunInputRequest>,
    val approvals: List<PendingApprovalItem>,
    val minimizedInputIds: Set<String>,
)

internal fun observeConversationPendingDecisions(context: Context, conversationId: String): Flow<ConversationPendingDecisions> =
    combine(
        RunUserInput.observeConversation(conversationId),
        RunUserInput.minimized,
        PendingApprovalInboxService.observePending(context.applicationContext),
    ) { inputs, minimized, approvals ->
        val store = NexoExecutionStore.get(context.applicationContext)
        ConversationPendingDecisions(
            inputs = inputs,
            approvals = ownedApprovals(approvals, conversationId) { runId ->
                store.find(NexoRunMapper.canonicalRunId(runId))?.request?.let {
                    ApprovalRunOwner(it.sessionId, it.parentRunId?.value)
                }
            },
            minimizedInputIds = minimized.intersect(inputs.mapTo(mutableSetOf()) { it.part.requestId }),
        )
    }.flowOn(Dispatchers.IO)

internal suspend fun approvalsForConversation(
    items: List<PendingApprovalItem>,
    conversationId: String,
    sessionForRun: suspend (String) -> io.github.zhh_lgtm.nexo.kernel.api.SessionId?,
): List<PendingApprovalItem> = ownedApprovals(items, conversationId) { id ->
    sessionForRun(id)?.let { ApprovalRunOwner(it) }
}

internal data class ApprovalRunOwner(val session: SessionId?, val parent: String? = null)

internal suspend fun ownedApprovals(
    items: List<PendingApprovalItem>,
    conversationId: String,
    lookup: suspend (String) -> ApprovalRunOwner?,
): List<PendingApprovalItem> {
    if (conversationId.isBlank()) return emptyList()
    return indexApprovalsBySession(items, lookup)[NexoRunMapper.canonicalSessionId(conversationId)].orEmpty()
}

/** Resolve each run once per inbox emission, shared across all conversation rows. */
internal suspend fun indexApprovalsBySession(
    items: List<PendingApprovalItem>,
    lookup: suspend (String) -> ApprovalRunOwner?,
): Map<SessionId, List<PendingApprovalItem>> {
    val cache = mutableMapOf<String, ApprovalRunOwner?>()
    suspend fun resolve(id: String): ApprovalRunOwner? {
        if (id !in cache) cache[id] = lookup(id) ?: NexoRunMapper.canonicalRunId(id).value
            .takeIf { it != id }?.let { lookup(it) }
        return cache[id]
    }
    val result = mutableMapOf<SessionId, MutableList<PendingApprovalItem>>()
    items.forEach { item ->
        var id = item.runId
        var session: SessionId? = null
        val visited = mutableSetOf<String>()
        while (id.isNotBlank() && visited.add(id) && visited.size <= 64) {
            val record = resolve(id)
            session = record?.session ?: session
            id = record?.parent?.takeIf(String::isNotBlank)
                ?: if (record?.session == null) id.substringBeforeLast("-resume-", "") else ""
        }
        session?.let { result.getOrPut(it) { mutableListOf() }.add(item) }
    }
    return result
}

internal fun observePendingConversationIndex(context: Context): Flow<Set<SessionId>> {
    val appContext = context.applicationContext
    val approvalSessions = PendingApprovalInboxService.observePending(appContext).map { approvals ->
        val store = NexoExecutionStore.get(appContext)
        indexApprovalsBySession(approvals) { runId ->
            store.find(NexoRunMapper.canonicalRunId(runId))?.request?.let {
                ApprovalRunOwner(it.sessionId, it.parentRunId?.value)
            }
        }.keys
    }.flowOn(Dispatchers.IO)
    return combine(RunUserInput.pending, approvalSessions) { inputs, approvals ->
        val sessions = approvals.toMutableSet()
        inputs.mapNotNullTo(sessions) { input ->
            input.conversationId?.takeIf(String::isNotBlank)?.let(NexoRunMapper::canonicalSessionId)
        }
        sessions.toSet()
    }
}
