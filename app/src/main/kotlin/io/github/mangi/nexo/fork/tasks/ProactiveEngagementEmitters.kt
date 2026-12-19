package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class DefaultProactiveEngagementDataSource(context: Context) : ProactiveEngagementDataSource {
    private val appContext = context.applicationContext ?: context

    override suspend fun dueOrOverdueCommitments(nowMs: Long): List<CommitmentItem> = withContext(Dispatchers.IO) {
        tryProactiveSource {
            val dao = NexoAutomationDatabase.get(appContext).agentTaskDao()
            val defs = dao.definitionsNow().filter { it.enabled }.associateBy { it.id }
            val schedules = dao.schedulesNow().filter { !it.paused && it.nextRunAt != null }
            val out = mutableListOf<CommitmentItem>()
            for (sched in schedules) {
                val def = defs[sched.definitionId] ?: continue
                if (def.title.startsWith("习惯提醒") || def.runKind == AgentTaskRunKind.MAINTENANCE) continue
                val nextAt = sched.nextRunAt ?: continue
                val isReminderLike = def.title.contains("提醒") || def.title.contains("待办") || def.title.contains("承诺") ||
                    sched.kind == AgentScheduleKind.ONCE
                if (!isReminderLike) continue
                val overdue = nextAt <= nowMs && nowMs - nextAt <= OVERDUE_LOOKBACK_MS
                val upcoming = nextAt > nowMs && nextAt - nowMs <= UPCOMING_WINDOW_MS
                if (overdue || upcoming) {
                    out += CommitmentItem(
                        id = "${def.id}:$nextAt",
                        title = def.title.trim().ifBlank { "待办提醒" },
                        dueAtMs = nextAt,
                        overdue = overdue,
                    )
                }
            }
            out.sortedBy { it.dueAtMs }.take(5)
        }.getOrDefault(emptyList())
    }

    override suspend fun recentFailedOrWaitingRuns(nowMs: Long, lookbackMs: Long): List<StatusAlertItem> =
        withContext(Dispatchers.IO) {
            tryProactiveSource {
                val dao = NexoAutomationDatabase.get(appContext).agentTaskDao()
                val defs = dao.definitionsNow().associateBy { it.id }
                val cutoff = nowMs - lookbackMs
                val alerts = mutableListOf<StatusAlertItem>()

                for (def in defs.values) {
                    val recentRuns = dao.runsForDefinition(def.id)
                        .filter { it.updatedAt >= cutoff && it.state.name in ALERT_RUN_STATUSES }
                    for (run in recentRuns.takeLast(2)) {
                        alerts += StatusAlertItem(
                            runId = run.id,
                            taskTitle = def.title.trim().ifBlank { "后台任务" },
                            status = run.state.name,
                            summary = run.errorMessage.orEmpty().trim().ifBlank { run.errorCode.orEmpty().trim() },
                            updatedAtMs = run.updatedAt,
                        )
                    }
                }

                dao.openAttention()
                    .filter { it.createdAt >= cutoff }
                    .forEach { attn ->
                        val title = attn.title.trim().ifBlank { "后台任务" }
                        alerts += StatusAlertItem(
                            runId = attn.runId.ifBlank { "attn:${attn.id}" },
                            taskTitle = title,
                            status = "WAITING_ATTENTION",
                            summary = attn.body.trim(),
                            updatedAtMs = attn.createdAt,
                        )
                    }

                alerts.distinctBy { it.runId }.sortedByDescending { it.updatedAtMs }.take(5)
            }.getOrDefault(emptyList())
        }

    override fun lastUserActivityMs(): Long = MemoryAutomationSettingsStore.lastActivity(appContext)

    companion object {
        const val UPCOMING_WINDOW_MS = 6L * 60L * 60L * 1_000L
        const val OVERDUE_LOOKBACK_MS = 24L * 60L * 60L * 1_000L
        private val ALERT_RUN_STATUSES = setOf("FAILED", "WAITING_APPROVAL", "WAITING_ATTENTION")
    }
}
