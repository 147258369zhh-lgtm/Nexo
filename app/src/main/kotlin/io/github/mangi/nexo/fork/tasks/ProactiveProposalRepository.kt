package io.github.mangi.nexo.fork.tasks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2ProactiveProposalEmitter
import io.github.mangi.nexo.agent.plugin2.Plugin2WatcherEngine
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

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
    headsUpNotifier: (Context, String, String, String) -> Unit = { ctx, id, title, text ->
        runCatching { postProactiveHeadsUpNotification(ctx, id, title, text) }
    },
) : ProactiveDecisions(
    context = context,
    daoProvider = { NexoAutomationDatabase.get(it).proactiveProposalDao() },
    governance = governance,
    clock = clock,
    headsUpNotifier = headsUpNotifier,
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
        const val HEADS_UP_CHANNEL_ID = "nexo-proactive-heads-up"
        const val DEFAULT_TTL_MS = ProactiveActions.DEFAULT_TTL_MS

        internal fun postProactiveHeadsUpNotification(
            context: Context,
            id: String,
            title: String,
            text: String,
        ) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(
                NotificationChannel(
                    HEADS_UP_CHANNEL_ID,
                    "主动助手重要提醒",
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            val open = PendingIntent.getActivity(
                context,
                id.hashCode(),
                NexoUiContract.launchIntent(context),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, HEADS_UP_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title.take(100))
                .setContentText(text.take(300))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(2_000)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(id.hashCode(), notification)
        }
        const val DEFAULT_SNOOZE_MS = ProactiveDecisions.DEFAULT_SNOOZE_MS
        const val TERMINAL_RETENTION_MS = ProactiveDecisions.TERMINAL_RETENTION_MS

        const val ACTION_COPY_CODE = ProactiveActions.ACTION_COPY_CODE
        const val ACTION_OPEN_TRAVEL_BRIEF = ProactiveActions.ACTION_OPEN_TRAVEL_BRIEF
        const val ACTION_REVIEW_BILL = ProactiveActions.ACTION_REVIEW_BILL
        const val ACTION_PREPARE_MEETING_BRIEF = ProactiveActions.ACTION_PREPARE_MEETING_BRIEF
        const val ACTION_OPEN_DIGEST = ProactiveActions.ACTION_OPEN_DIGEST
        const val ACTION_SCREENSHOT_QUICK_ACTIONS = ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS
        const val ACTION_CREATE_REMINDER_TASK = ProactiveActions.ACTION_CREATE_REMINDER_TASK
        const val ACTION_CREATE_ROUTINE_TASK = ProactiveActions.ACTION_CREATE_ROUTINE_TASK
        const val ACTION_LOCAL_REVIEW_ONLY = ProactiveActions.ACTION_LOCAL_REVIEW_ONLY
        const val ACTION_COMMITMENT_FOLLOW_UP = ProactiveActions.ACTION_COMMITMENT_FOLLOW_UP
        const val ACTION_STATUS_ALERT = ProactiveActions.ACTION_STATUS_ALERT
        const val ACTION_PROACTIVE_CHECK_IN = ProactiveActions.ACTION_PROACTIVE_CHECK_IN

        fun forContext(context: Context): ProactiveProposalRepository =
            ProactiveProposalRepository(context.applicationContext ?: context)

        suspend fun resumeApprovedProposal(
            context: Context,
            proposalId: String,
            approvalId: String,
            clock: () -> Long = System::currentTimeMillis,
        ): ProactiveExecutionResult = ProactiveProposalRepository(context, clock = clock)
            .resumeApprovedProposal(proposalId, approvalId)

        /**
         * Binds [Plugin2WatcherEngine.globalProposalEmitter] so Live Space plugin watchers
         * (`emitProposal = true`) route into [ProactiveProposalRepository] via [AttentionGovernanceEngine].
         */
        fun installPluginWatcherBridge(
            context: Context,
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            repositoryProvider: (Context) -> ProactiveProposalRepository = ::forContext,
        ) {
            val app = context.applicationContext ?: context
            Plugin2WatcherEngine.globalProposalEmitter = Plugin2ProactiveProposalEmitter {
                pluginId, watcherId, title, summary, urgency, actionPayloadJson, dedupKey ->
                val draft = buildPluginWatcherDraft(
                    pluginId = pluginId,
                    watcherId = watcherId,
                    title = title,
                    summary = summary,
                    urgency = urgency,
                    actionPayloadJson = actionPayloadJson,
                    dedupKey = dedupKey,
                )
                scope.launch {
                    tryProactiveSource { repositoryProvider(app).submit(draft) }
                }
            }
        }

        internal fun buildPluginWatcherDraft(
            pluginId: String,
            watcherId: String,
            title: String,
            summary: String,
            urgency: String,
            actionPayloadJson: String,
            dedupKey: String,
        ): ProactiveProposalDraft {
            val mappedUrgency = when (urgency.trim().lowercase()) {
                "critical", "high" -> ProactiveProposalUrgency.HIGH
                "low" -> ProactiveProposalUrgency.LOW
                else -> ProactiveProposalUrgency.NORMAL
            }
            val payloadObj = JSONObject(actionPayloadJson)
            payloadObj.put("pluginId", pluginId).put("watcherId", watcherId)
            return ProactiveProposalDraft(
                dedupKey = dedupKey.trim().ifBlank { "plugin2:$pluginId:$watcherId:${summary.hashCode()}" },
                category = ProactiveProposalCategory.PLUGIN,
                urgency = mappedUrgency,
                title = title.trim().ifBlank { pluginId }.take(60),
                shortSummary = summary.trim().take(80),
                sourcePackage = "plugin2:${pluginId.trim()}",
                actionType = ACTION_LOCAL_REVIEW_ONLY,
                actionPayloadJson = payloadObj.toString(),
                ttlMs = DEFAULT_TTL_MS,
                cooldownMs = AttentionGovernanceEngine.DEFAULT_COOLDOWN_MS,
            )
        }
    }
}
