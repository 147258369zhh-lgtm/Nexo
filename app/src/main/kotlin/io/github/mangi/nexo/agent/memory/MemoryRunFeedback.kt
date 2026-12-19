package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.agent.learning.AgentLearningFeedbackStore
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.learning.LearningPolicy
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun NexoMemoryWorkspace.feedback(context: Context): List<NexoMemoryWorkspace.Feedback> = withContext(Dispatchers.IO) {
    LearningDatabase.get(context).memoryDao().recentWorkspaceFeedback().map {
        NexoMemoryWorkspace.Feedback(it.scopes.lineSequence().firstOrNull().orEmpty(), it.detail, it.updatedAt)
    }
}

/** Do not turn arbitrary model feedback, commands or tool results into lasting instructions. */
internal fun NexoMemoryWorkspace.lessons(events: List<AgentEvent>): List<NexoMemoryWorkspace.Lesson> {
    val receipts = events.mapNotNull { event ->
        when (event) {
            is AgentEvent.ToolStarted -> NexoMemoryWorkspace.ToolReceipt(event.round, event.toolCallId, event.name, started = true)
            is AgentEvent.ToolFinished -> NexoMemoryWorkspace.ToolReceipt(
                event.round, event.toolCallId, event.name, started = false,
                failureCode = event.failureCode.takeIf { !event.effectUnknown && event.success == false },
            )
            else -> null
        }
    }
    return evaluateLessons(receipts)
}

internal suspend fun NexoMemoryWorkspace.consumeRunFeedback(context: Context, canonicalId: String, scope: AgentMemoryScope?,
    humanTurn: String, events: List<AgentEvent>, completed: Boolean) {
    if (scope == null || scope == AgentMemoryScope.GLOBAL || !AgentMemoryRepository.isEnabled() ||
        !MemoryAutomationPolicy.allowed(humanTurn) || MemoryAutomationPolicy.sensitive(humanTurn) ||
        MemoryAutomationPolicy.attemptsContextOverride(humanTurn)) return
    val settings = MemoryAutomationSettingsStore.read(context)
    if (!settings.extractMemory || !settings.captureProcedures) return
    val notes = lessons(events)
    val observed = events.filterIsInstance<AgentEvent.ToolFinished>()
        .any { it.name == "learning_feedback" && it.success == true && !it.effectUnknown }
    val report = observed && AgentLearningFeedbackStore(context).recent(100)
        .any { it.runId == canonicalId }
    if (notes.isEmpty() && !report) return
    val id = "experience:" + LearningPolicy.evidenceHash(canonicalId)
    val now = System.currentTimeMillis()
    val db = LearningDatabase.get(context)
    NexoBackupOperations.exclusive { MemoryReviewRepository.transaction(db) { repository ->
        val dao = db.memoryDao()
        if (dao.job(id) != null) return@transaction
        val written = notes.count { lesson ->
            repository.writeActive(scope, LayeredMemoryRouting.EXPERIENCE, lesson.topic, lesson.content, lesson.proof,
                "experience:$canonicalId", MemoryWriteOrigin.VERIFIED)?.status == "active"
        }
        val detail = when {
            written > 0 -> "已核对运行回执并更新 $written 条经验记忆"
            report && completed -> "已收到本次自反馈；没有可独立证实的新经验"
            report -> "本次自反馈已记录，运行未完成；不将自评作为成功证据"
            else -> "运行回执已核对；没有新增可用经验"
        }
        dao.insertJob(MemoryJob(id, "run_feedback", scope.key, "", now, status = "done", detail = detail))
    } }
}
