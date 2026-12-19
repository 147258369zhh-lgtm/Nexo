package io.github.mangi.nexo.agent.workflow

import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryExtractionApplier
import io.github.mangi.nexo.agent.memory.MemoryExtractionRouting
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object NotebookExtractionDispatcher {
    suspend fun commitMemory(context: Context, item: NotebookExtractedMemory): Unit = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val normalizedLayer = item.normalizedLayer
        val isProject = normalizedLayer == "project"
        val targetScope = if (isProject) {
            val knownProjects = MemoryExtractionApplier.loadKnownProjects(app)
            val matchedId = MemoryExtractionRouting.inferProjectIdByName("${item.topic}\n${item.content}", knownProjects)
            matchedId?.let { AgentMemoryScope.fromPath("project", it) } ?: AgentMemoryScope.GLOBAL
        } else {
            AgentMemoryScope.GLOBAL
        }
        val proposed = MemoryReviewRepository.open(app).propose(
            scope = targetScope,
            layer = normalizedLayer,
            topic = item.topic,
            content = item.content,
            evidence = "独立记事本智能提取：${item.topic} — ${item.content}",
            source = "notebook:${item.sourceNoteId.ifBlank { "hub" }}",
            explicitlyRequested = true,
            userCuratedImport = true,
            explicitTier = if (isProject) MemoryTier.L2_SPECIALIZED.wire else "",
            explicitDomain = if (isProject) MemoryDomain.PROJECT.wire else "",
        )
        // A rejected item must not bypass storage policy by writing directly to MEMORY.md.
        check(proposed != null) { "这条内容未通过记忆存储校验" }
    }

    suspend fun commitScheduledTask(context: Context, item: NotebookExtractedTask) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val rule = item.scheduleRule(ZonedDateTime.now())
        AutomationRepository(AgentTaskDatabase.get(app)).save(
            existing = null,
            title = item.title,
            prompt = item.prompt,
            spec = AutomationSpec(),
            trigger = null,
            schedule = rule,
            kind = AgentTaskRunKind.CHAT,
        )
        AgentTaskWorkScheduler.refreshNextDeadline(app)
    }

    suspend fun commitReminder(context: Context, item: NotebookExtractedReminder) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val key = UUID.nameUUIDFromBytes(
            "notebook-manual-reminder:${item.id}:${item.dueAtEpochMs}:${item.content}".toByteArray(Charsets.UTF_8),
        ).toString()
        val created = AutomationRepository(AgentTaskDatabase.get(app)).createNotebookReminder(
            key, item.content, item.dueAtEpochMs, ZoneId.systemDefault().id,
        )
        check(created) { "提醒时间已过，请调整时间后重试" }
        AgentTaskWorkScheduler.refreshNextDeadline(app)
    }
}
