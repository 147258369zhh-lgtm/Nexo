package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_CREATE_REMINDER_TASK
import io.github.mangi.nexo.fork.tasks.ProactiveActions.ACTION_CREATE_ROUTINE_TASK
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface ProactiveUiAction {
    data class OpenDigest(val title: String, val body: String) : ProactiveUiAction
    data class LaunchChatPrompt(val prompt: String, val attachmentUri: String? = null) : ProactiveUiAction
    data class OpenPluginPage(val pluginId: String, val page: String = "") : ProactiveUiAction
}

sealed interface ProactiveExecutionResult {
    val message: String
    val uiAction: ProactiveUiAction? get() = null

    data class Executed(
        override val message: String,
        val proposal: ProactiveProposalEntity,
        override val uiAction: ProactiveUiAction? = null,
    ) : ProactiveExecutionResult
    data class PendingApproval(val approvalId: String, override val message: String) : ProactiveExecutionResult
    data class Denied(override val message: String) : ProactiveExecutionResult
    data class NotFound(override val message: String = "建议已失效") : ProactiveExecutionResult
}

/** Bind approval storage and the automation transaction in the host. Only approved actions reach dispatch. */
abstract class ProactiveDecisions(
    context: Context,
    daoProvider: (Context) -> ProactiveProposalDao,
    governance: AttentionGovernanceEngine,
    clock: () -> Long,
    headsUpNotifier: (Context, String, String, String) -> Unit,
    private val permissionModeProvider: suspend () -> AgentPermissionMode,
    private val approvalTtlMs: Long,
) : ProactiveProposalStore(context, daoProvider, governance, clock, headsUpNotifier) {
    protected abstract suspend fun latestApproval(runId: String): PendingApprovalItem?
    protected abstract suspend fun enqueueIfCurrent(item: PendingApprovalItem, expected: PendingApprovalItem?): Boolean
    protected abstract suspend fun cancelApprovals(runId: String)
    protected abstract suspend fun refreshNextDeadline()
    protected abstract fun copyCode(code: String): Boolean
    protected abstract suspend fun inTransaction(
        block: suspend (ProactiveProposalDao, AgentTaskDao, AutomationRepository) -> ProactiveExecutionResult,
    ): ProactiveExecutionResult

    suspend fun accept(id: String) = transition(id, ProactiveProposalStatus.ACCEPTED)

    suspend fun dismiss(id: String) = transition(id, ProactiveProposalStatus.DISMISSED)

    suspend fun snooze(id: String, durationMs: Long = DEFAULT_SNOOZE_MS) =
        transition(id, ProactiveProposalStatus.SNOOZED, durationMs)

    suspend fun markExecuted(id: String) = transition(id, ProactiveProposalStatus.EXECUTED)

    private suspend fun transition(
        id: String,
        status: ProactiveProposalStatus,
        durationMs: Long = 0L,
    ): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        decisionMutex.withLock {
            val current = proposalDao().getById(id) ?: return@withLock null
            val now = clock()
            val until = if (status == ProactiveProposalStatus.SNOOZED) {
                val delay = durationMs.coerceAtLeast(60_000L)
                if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
            } else null
            if (proposalDao().transitionActive(id, now, status.name, until) != 1) return@withLock null
            tryProactiveSource { cancelApprovals("proactive:$id") }
            when (status) {
                ProactiveProposalStatus.DISMISSED -> governance.recordDismissed(current.parsedCategory(), current.sourcePackage)
                ProactiveProposalStatus.ACCEPTED, ProactiveProposalStatus.EXECUTED ->
                    governance.recordAccepted(current.parsedCategory(), current.sourcePackage)
                else -> Unit
            }
            current.copy(status = status.name, snoozeUntil = until)
        }
    }

    suspend fun pruneExpired(): Int = withContext(Dispatchers.IO) {
        val now = clock()
        val expired = proposalDao().expireStale(now)
        val pruned = proposalDao().pruneTerminalOlderThan(now - TERMINAL_RETENTION_MS)
        expired + pruned
    }

    /**
     * Executes a user-tapped proposal action under Option B [PolicyEngine] + 4 Hard Red Lines +
     * Pending Approval Inbox. Proactive watchers never invoke this automatically.
     */
    suspend fun executeProposal(id: String): ProactiveExecutionResult = decide(id, null)

    suspend fun resumeApprovedProposal(proposalId: String, approvalId: String): ProactiveExecutionResult =
        decide(proposalId, approvalId)

    private suspend fun decide(id: String, approvalId: String?): ProactiveExecutionResult = withContext(Dispatchers.IO) {
        val result = decisionMutex.withLock {
            val proposal = proposalDao().getById(id) ?: return@withLock ProactiveExecutionResult.NotFound()
            val action = ProactiveProposalAuthorization.from(proposal)
                ?: return@withLock ProactiveExecutionResult.NotFound()
            if (!action.isActive(clock())) return@withLock ProactiveExecutionResult.NotFound()
            val mode = tryProactiveSource { permissionModeProvider() }.getOrDefault(AgentPermissionMode.MANUAL_APPROVAL)
            val decision = PolicyEngine.evaluate(action.request, mode)
            if (decision is PolicyDecision.Deny) return@withLock ProactiveExecutionResult.Denied(decision.message)

            val latest = latestApproval(action.runId)
            val now = clock()
            if (!action.isActive(now)) return@withLock ProactiveExecutionResult.NotFound()
            when {
                approvalId != null -> {
                    if (latest == null || latest.approvalId != approvalId || !action.approved(latest, now)) {
                        return@withLock ProactiveExecutionResult.NotFound()
                    }
                    executeOnce(action, latest)
                }
                latest != null && action.pending(latest, now) -> ProactiveExecutionResult.PendingApproval(
                    latest.approvalId,
                    "该建议已在待审批队列中，请前往审批",
                )
                // A crash between the durable approval and dispatch can be retried from the same card.
                latest != null && action.approved(latest, now) -> executeOnce(action, latest)
                else -> {
                    if (decision is PolicyDecision.AskUser) {
                        val item = action.newRequest(decision, now, approvalTtlMs)
                        val pending = if (enqueueIfCurrent(item, latest)) item else latestApproval(action.runId)
                        if (pending == null || !action.pending(pending, clock())) {
                            return@withLock ProactiveExecutionResult.NotFound()
                        }
                        ProactiveExecutionResult.PendingApproval(pending.approvalId, "已转入待审批队列")
                    } else {
                        executeOnce(action, latest, requireApproval = false)
                    }
                }
            }
        }
        if (result is ProactiveExecutionResult.Executed && result.proposal.actionType in
            setOf(ACTION_CREATE_REMINDER_TASK, ACTION_CREATE_ROUTINE_TASK)
        ) {
            tryProactiveSource { refreshNextDeadline() }
        }
        result
    }

    private suspend fun executeOnce(
        action: ProactiveProposalAuthorization,
        approval: PendingApprovalItem?,
        requireApproval: Boolean = true,
    ): ProactiveExecutionResult {
        val proposal = action.proposal
        val result = try {
            inTransaction { dao, tasks, automation ->
                if (dao.getById(proposal.id) != proposal) return@inTransaction ProactiveExecutionResult.NotFound()
                val now = clock()
                if (requireApproval && (approval == null || !action.approved(approval, now))) {
                    return@inTransaction ProactiveExecutionResult.NotFound()
                }
                if (dao.transitionActive(proposal.id, now, ProactiveProposalStatus.EXECUTED.name) != 1) {
                    return@inTransaction ProactiveExecutionResult.NotFound()
                }
                val current = latestApproval(action.runId)
                if (current != approval || !action.isActive(clock())) throw ActionUnavailable()
                if (requireApproval && (current == null || !action.approved(current, clock()))) throw ActionUnavailable()
                currentCoroutineContext().ensureActive()
                val (message, uiAction) = ProactiveLocalActions(tasks, automation, clock, ::copyCode)
                    .perform(proposal, action.payload)
                val updated = proposal.copy(status = ProactiveProposalStatus.EXECUTED.name, snoozeUntil = null)
                ProactiveExecutionResult.Executed(message, updated, uiAction)
            }
        } catch (_: ActionUnavailable) {
            return ProactiveExecutionResult.NotFound()
        }
        if (result is ProactiveExecutionResult.Executed) {
            governance.recordAccepted(proposal.parsedCategory(), proposal.sourcePackage)
        }
        return result
    }

    companion object {
        private val decisionMutex = Mutex()
        const val DEFAULT_SNOOZE_MS = 60L * 60L * 1_000L
        const val TERMINAL_RETENTION_MS = 14L * 24L * 60L * 60L * 1_000L
    }
}
