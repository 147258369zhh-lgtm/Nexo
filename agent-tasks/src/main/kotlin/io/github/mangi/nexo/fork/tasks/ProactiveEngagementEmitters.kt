package io.github.mangi.nexo.fork.tasks

import android.content.Context
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

data class CommitmentItem(
    val id: String,
    val title: String,
    val dueAtMs: Long,
    val overdue: Boolean,
)

data class StatusAlertItem(
    val runId: String,
    val taskTitle: String,
    val status: String,
    val summary: String,
    val updatedAtMs: Long,
)

interface ProactiveEngagementDataSource {
    suspend fun dueOrOverdueCommitments(nowMs: Long): List<CommitmentItem>
    suspend fun recentFailedOrWaitingRuns(nowMs: Long, lookbackMs: Long): List<StatusAlertItem>
    fun lastUserActivityMs(): Long
}

/**
 * Deterministic proactive engagement emitters:
 * 1. Commitment / reminder follow-up (`commitmentFollowUpEnabled`)
 * 2. Background automation status alerts (`statusAlertEnabled`)
 * 3. Opt-in gentle conversational check-in (`proactiveCheckInEnabled`, default OFF)
 */
class ProactiveEngagementEmitters(
    context: Context,
    private val repository: ProactiveProposalStore,
    private val dataSource: ProactiveEngagementDataSource,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneId: () -> ZoneId = ZoneId::systemDefault,
) {
    private val appContext = context.applicationContext ?: context
    private val prefs = AttentionGovernancePrefs(appContext)

    suspend fun scanCommitmentFollowUps(nowMs: Long = clock()): List<ProactiveProposalEntity> {
        val settings = repository.governanceEngine().settings()
        if (!settings.enabled || !settings.commitmentFollowUpEnabled) return emptyList()
        val dayIso = Instant.ofEpochMilli(nowMs).atZone(zoneId()).toLocalDate().toString()
        val items = tryProactiveSource { dataSource.dueOrOverdueCommitments(nowMs) }.getOrDefault(emptyList())
        val emitted = mutableListOf<ProactiveProposalEntity>()
        for (item in items) {
            val statusLabel = if (item.overdue) "已到期 · 待跟进" else "即将到期 · 可提前处理"
            val payload = JSONObject()
                .put("commitmentId", item.id)
                .put("title", item.title)
                .put("dueAtMs", item.dueAtMs)
                .put("overdue", item.overdue)
                .toString()
            val draft = ProactiveProposalDraft(
                dedupKey = "commitment:${item.id}:$dayIso",
                category = ProactiveProposalCategory.COMMITMENT,
                urgency = if (item.overdue) ProactiveProposalUrgency.HIGH else ProactiveProposalUrgency.NORMAL,
                title = "待办跟进 · ${item.title.take(12)}",
                shortSummary = statusLabel.take(12),
                actionType = ProactiveActions.ACTION_COMMITMENT_FOLLOW_UP,
                actionPayloadJson = payload,
                ttlMs = 24L * 60L * 60L * 1_000L,
                cooldownMs = 6L * 60L * 60L * 1_000L,
            )
            repository.submit(draft).proposal?.let(emitted::add)
        }
        return emitted
    }

    suspend fun scanStatusAlerts(nowMs: Long = clock()): List<ProactiveProposalEntity> {
        val settings = repository.governanceEngine().settings()
        if (!settings.enabled || !settings.statusAlertEnabled) return emptyList()
        val items = tryProactiveSource { dataSource.recentFailedOrWaitingRuns(nowMs, STATUS_ALERT_LOOKBACK_MS) }
            .getOrDefault(emptyList())
        val emitted = mutableListOf<ProactiveProposalEntity>()
        for (item in items) {
            val shortLabel = when {
                item.status.contains("WAIT", ignoreCase = true) -> "等待处理 · 点击查看"
                else -> "执行失败 · 点击重试"
            }
            val payload = JSONObject()
                .put("runId", item.runId)
                .put("taskTitle", item.taskTitle)
                .put("status", item.status)
                .put("summary", item.summary.take(200))
                .toString()
            val draft = ProactiveProposalDraft(
                dedupKey = "status_alert:${item.runId}",
                category = ProactiveProposalCategory.STATUS_ALERT,
                urgency = ProactiveProposalUrgency.HIGH,
                title = "任务异常 · ${item.taskTitle.take(12)}",
                shortSummary = shortLabel.take(12),
                actionType = ProactiveActions.ACTION_STATUS_ALERT,
                actionPayloadJson = payload,
                ttlMs = 12L * 60L * 60L * 1_000L,
                cooldownMs = 12L * 60L * 60L * 1_000L,
            )
            repository.submit(draft).proposal?.let(emitted::add)
        }
        return emitted
    }

    suspend fun emitCheckInIfEligible(nowMs: Long = clock()): ProactiveProposalEntity? {
        val governance = repository.governanceEngine()
        val settings = governance.settings()
        if (!settings.enabled || !settings.proactiveCheckInEnabled) return null
        if (governance.isQuietHours(nowMs)) return null

        val lastCheckIn = prefs.lastCheckInAt()
        if (lastCheckIn > 0L && nowMs - lastCheckIn in 0L until CHECK_IN_INTERVAL_MS) return null
        val lastChat = tryProactiveSource { dataSource.lastUserActivityMs() }.getOrNull() ?: return null
        if (lastChat > 0L && nowMs - lastChat in 0L until CHECK_IN_INTERVAL_MS) return null

        val dayIso = Instant.ofEpochMilli(nowMs).atZone(zoneId()).toLocalDate().toString()
        val payload = JSONObject()
            .put("date", dayIso)
            .put("prompt", "帮我一起梳理一下今天的重点安排，或者随便聊聊近况。")
            .toString()
        val draft = ProactiveProposalDraft(
            dedupKey = "checkin:$dayIso",
            category = ProactiveProposalCategory.CHECK_IN,
            urgency = ProactiveProposalUrgency.NORMAL,
            title = "今日轻聊 · 聊聊近况",
            shortSummary = "梳理今日重点或聊聊",
            actionType = ProactiveActions.ACTION_PROACTIVE_CHECK_IN,
            actionPayloadJson = payload,
            ttlMs = 16L * 60L * 60L * 1_000L,
            cooldownMs = CHECK_IN_INTERVAL_MS,
        )
        val result = repository.submit(draft, allowHeadsUpNotification = false)
        if (result.proposal != null) {
            prefs.markCheckInAt(nowMs)
        }
        return result.proposal
    }

    companion object {
        const val STATUS_ALERT_LOOKBACK_MS = 12L * 60L * 60L * 1_000L
        const val CHECK_IN_INTERVAL_MS = 18L * 60L * 60L * 1_000L
    }
}
