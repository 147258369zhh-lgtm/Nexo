package io.github.mangi.nexo.agent.workflow

import android.content.Context
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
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

class NotebookExtractionActions(
    private val projectFor: suspend (Context, String) -> String?,
    private val propose: suspend (Context, MemoryProposal) -> Boolean,
    private val automation: (Context) -> AutomationRepository,
    private val refreshNextDeadline: suspend (Context) -> Unit,
) {
    data class MemoryProposal(
        val scope: AgentMemoryScope,
        val layer: String,
        val topic: String,
        val content: String,
        val evidence: String,
        val source: String,
        val explicitTier: String,
        val explicitDomain: String,
    )

    suspend fun commitMemory(context: Context, item: NotebookExtractedMemory): Unit = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val normalizedLayer = item.normalizedLayer
        val isProject = normalizedLayer == "project"
        val targetScope = if (isProject) {
            val matchedId = projectFor(app, "${item.topic}\n${item.content}")
            matchedId?.let { AgentMemoryScope.fromPath("project", it) } ?: AgentMemoryScope.GLOBAL
        } else {
            AgentMemoryScope.GLOBAL
        }
        val proposal = MemoryProposal(
            scope = targetScope,
            layer = normalizedLayer,
            topic = item.topic,
            content = item.content,
            evidence = "独立记事本智能提取：${item.topic} — ${item.content}",
            source = "notebook:${item.sourceNoteId.ifBlank { "hub" }}",
            explicitTier = if (isProject) MemoryTier.L2_SPECIALIZED.wire else "",
            explicitDomain = if (isProject) MemoryDomain.PROJECT.wire else "",
        )
        // A rejected item must not bypass storage policy by writing directly to MEMORY.md.
        check(propose(app, proposal)) { "这条内容未通过记忆存储校验" }
    }

    suspend fun commitScheduledTask(context: Context, item: NotebookExtractedTask) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val rule = item.scheduleRule(ZonedDateTime.now())
        automation(app).save(
            existing = null,
            title = item.title,
            prompt = item.prompt,
            spec = AutomationSpec(),
            trigger = null,
            schedule = rule,
            kind = AgentTaskRunKind.CHAT,
        )
        refreshNextDeadline(app)
    }

    suspend fun commitReminder(context: Context, item: NotebookExtractedReminder) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val key = UUID.nameUUIDFromBytes(
            "notebook-manual-reminder:${item.id}:${item.dueAtEpochMs}:${item.content}".toByteArray(Charsets.UTF_8),
        ).toString()
        val created = automation(app).createNotebookReminder(
            key, item.content, item.dueAtEpochMs, ZoneId.systemDefault().id,
        )
        check(created) { "提醒时间已过，请调整时间后重试" }
        refreshNextDeadline(app)
    }
}
