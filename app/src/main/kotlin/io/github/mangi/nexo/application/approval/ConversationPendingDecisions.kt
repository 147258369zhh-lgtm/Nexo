package io.github.mangi.nexo.application.approval

import android.content.Context
import io.github.mangi.nexo.agent.runtime.LegacyRunIds
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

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
            approvals = approvalsForConversation(approvals, conversationId) { runId ->
                store.find(LegacyRunIds.runId(runId))?.request?.sessionId
            },
            minimizedInputIds = minimized.intersect(inputs.mapTo(mutableSetOf()) { it.part.requestId }),
        )
    }.flowOn(Dispatchers.IO)

internal suspend fun approvalsForConversation(
    items: List<PendingApprovalItem>,
    conversationId: String,
    sessionForRun: suspend (String) -> io.github.zhh_lgtm.nexo.kernel.api.SessionId?,
): List<PendingApprovalItem> {
    val owner = NexoRunMapper.canonicalSessionId(conversationId)
    return items.filter { sessionForRun(it.runId) == owner }
}
