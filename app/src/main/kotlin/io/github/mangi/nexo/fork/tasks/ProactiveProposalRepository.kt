package io.github.mangi.nexo.fork.tasks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2ProactiveProposalEmitter
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import kotlinx.coroutines.CoroutineScope

/**
 * Durable repository & UI-safe facade for the `proactive_proposals` table in `nexo_automation.db`.
 * Enforces dedup cooldowns, Attention Governance routing, and Option B [ProactiveDecisions] gating on execution.
 */
internal class ProactiveProposalRepository(
    context: Context,
    clock: () -> Long = System::currentTimeMillis,
    governance: AttentionGovernanceEngine = AttentionGovernanceEngine(context, clock),
    permissionModeProvider: suspend () -> AgentPermissionMode = {
        AgentPermissionPolicy.effectiveMode()
    },
    headsUpNotifier: ((Context, String, String, String) -> Unit)? = null,
) : ProactiveDecisions(
    context = context,
    daoProvider = { NexoAutomationDatabase.get(it).proactiveProposalDao() },
    governance = governance,
    clock = clock,
    headsUpNotifier = { ctx, id, title, text ->
        if (headsUpNotifier != null) {
            headsUpNotifier(ctx, id, title, text)
            true
        } else {
            tryProactiveSource { proactiveNotifications.postHeadsUp(ctx, id, title, text) }.getOrDefault(false)
        }
    },
    permissionModeProvider = permissionModeProvider,
    approvalTtlMs = PendingApprovalInboxRepository.DEFAULT_TTL_MS,
) {
    private val appContext = context.applicationContext ?: context

    private val inbox = PendingApprovalInboxRepository(appContext, clock)

    override suspend fun latestApproval(runId: String) = inbox.latestForRun(runId)

    override suspend fun enqueueIfCurrent(item: PendingApprovalItem, expected: PendingApprovalItem?) =
        inbox.enqueueIfCurrent(item, expected)

    override suspend fun cancelApprovals(runId: String) = inbox.cancelForRun(runId)

    override suspend fun refreshNextDeadline() = AgentTaskWorkScheduler.refreshNextDeadline(appContext)

    override fun copyCode(code: String): Boolean {
        val cm = appContext.getSystemService(ClipboardManager::class.java) ?: return false
        return tryProactiveSource { cm.setPrimaryClip(ClipData.newPlainText("取件码", code)) }.isSuccess
    }

    override suspend fun inTransaction(
        block: suspend (ProactiveProposalDao, AgentTaskDao, AutomationRepository) -> ProactiveExecutionResult,
    ): ProactiveExecutionResult {
        val db = NexoAutomationDatabase.get(appContext)
        return db.withTransaction { block(db.proactiveProposalDao(), db.agentTaskDao(), AutomationRepository(db)) }
    }

    companion object {
        fun forContext(context: Context): ProactiveProposalRepository =
            ProactiveProposalRepository(context.applicationContext ?: context)

        suspend fun resumeApprovedProposal(
            context: Context,
            proposalId: String,
            approvalId: String,
            clock: () -> Long = System::currentTimeMillis,
        ): ProactiveExecutionResult = ProactiveProposalRepository(context, clock = clock)
            .resumeApprovedProposal(proposalId, approvalId)

        fun pluginWatcherEmitter(
            context: Context,
            scope: CoroutineScope,
            repositoryProvider: (Context) -> ProactiveProposalRepository = ::forContext,
        ): Plugin2ProactiveProposalEmitter {
            val app = context.applicationContext ?: context
            val proposals = PluginWatcherProposals(scope) { repositoryProvider(app) }
            return Plugin2ProactiveProposalEmitter(proposals::emit)
        }
    }
}
