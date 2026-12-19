package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import org.json.JSONObject

/** Preserve the signed-off decision for history. Reserve a one-shot before any external effect. */
internal class AutomationApprovalStore(private val context: Context, private val clock: () -> Long) : AutomationStepDecisions {
    override suspend fun readDecision(call: AutomationStepApproval, ticket: String): StepDecision? {
        val db = NexoRunDatabase.get(context)
        val inbox = PendingApprovalInboxRepository(context, clock)
        return db.withTransaction {
            val row = db.pendingApprovalDao().latestAutomationAction(call.taskRunId, call.action)
                ?.takeIf { it.approvalId == ticket } ?: return@withTransaction null
            val item = inbox.find(ticket) ?: return@withTransaction null
            val now = clock()
            if (!call.matches(item, ticket, now) || JSONObject(row.summaryJson).has(CONSUMED_AT)) {
                return@withTransaction null
            }
            when {
                item.status == PendingApprovalStatus.REJECTED -> StepDecision(false, item.expiresAtMs)
                call.allows(item, ticket, now) -> StepDecision(true, item.expiresAtMs)
                else -> null
            }
        }
    }

    override suspend fun claim(call: AutomationStepApproval, requestedId: String?): Boolean {
        val db = NexoRunDatabase.get(context)
        val inbox = PendingApprovalInboxRepository(context, clock)
        return db.withTransaction {
            val dao = db.pendingApprovalDao()
            val row = dao.latestAutomationAction(call.taskRunId, call.action) ?: return@withTransaction false
            val item = inbox.find(row.approvalId) ?: return@withTransaction false
            val now = clock()
            if (!call.allows(item, requestedId, now)) return@withTransaction false
            val summary = JSONObject(row.summaryJson)
            if (summary.has(CONSUMED_AT)) return@withTransaction false
            if (item.status == PendingApprovalStatus.APPROVED_RUN) return@withTransaction true
            dao.markAutomationConsumed(
                row.approvalId, row.runId, row.toolName, row.summaryJson,
                summary.put(CONSUMED_AT, now).toString(), now,
            ) == 1
        }
    }

    private companion object {
        const val CONSUMED_AT = "automation_consumed_at_ms"
    }
}
