package io.github.mangi.nexo.application.conversation

import android.content.Context
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.application.api.ExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class RetryReview(val explanation: String, val receipts: List<String> = emptyList()) {
    companion object {
        val UNKNOWN = RetryReview("找不到完整的执行记录。请先核对原任务的结果，再单独发送尚未完成的部分。")
        val CHANGED = RetryReview("会话或消息已改变，本次未重试。")
    }
}

/** A retry creates a fresh run. The previous execution must be terminal, complete and provably read-only. */
internal object ManualRetryReview {
    fun retryable(code: SystemNoticeCode): Boolean = code == SystemNoticeCode.Stopped ||
        code == SystemNoticeCode.RuntimeFailed || code == SystemNoticeCode.Interrupted || code == SystemNoticeCode.EmptyResult

    suspend fun inspect(context: Context, conversationId: String, originalRunId: String, notice: SystemNoticeCode): RetryReview? =
        withContext(Dispatchers.IO) {
            inspect(NexoExecutionStore.get(context), conversationId, originalRunId, notice)
        }

    internal fun inspect(store: ExecutionStore, conversationId: String, originalRunId: String, notice: SystemNoticeCode): RetryReview? {
        val id = NexoRunMapper.canonicalRunId(originalRunId)
        val run = store.find(id) ?: return RetryReview.UNKNOWN
        if (run.request.sessionId != NexoRunMapper.canonicalSessionId(conversationId) ||
            run.request.source !in setOf(RunSource.CHAT, RunSource.GOAL) || run.request.mode == RunMode.TASK ||
            run.request.parentRunId != null || run.lastSequence < 0
        ) return RetryReview.UNKNOWN
        val facts = mutableListOf<ExecutionFact>()
        var cursor = -1L
        while (cursor < run.lastSequence) {
            val events = store.timeline(id, cursor, 256)
            if (events.isEmpty()) return RetryReview.UNKNOWN
            events.forEach { commit ->
                if (commit.event.runId != id || commit.event.sequence != cursor + 1) return RetryReview.UNKNOWN
                cursor++
                facts += commit.fact
            }
        }
        if (run.lastSequence != cursor || run != store.find(id)) return RetryReview.UNKNOWN
        return assess(run.state, facts, notice)
    }

    internal fun assess(state: RunState, facts: List<ExecutionFact>, notice: SystemNoticeCode): RetryReview? {
        if (!retryable(notice)) return RetryReview.UNKNOWN
        if (facts.firstOrNull()?.type != RunEventType.RUN_CREATED ||
            facts.any { it.type == RunEventType.EVENT_OVERFLOW }
        ) return RetryReview.UNKNOWN
        val tools = facts.filter { it.type == RunEventType.TOOL_ITEM_STARTED || it.type == RunEventType.TOOL_ITEM_COMPLETED }
        val calls = tools.groupBy { it.itemId }
        val uncertain = calls.values.filter { items ->
            val started = items.first()
            val done = items.last()
            started.itemId == null || started.type != RunEventType.TOOL_ITEM_STARTED ||
                done.type != RunEventType.TOOL_ITEM_COMPLETED || items.size != 2 ||
                done.success == null || started.toolName != done.toolName ||
                NexoToolEffectClassifier.classify(started.toolName.orEmpty()) != EffectClass.READ
        }
        if (uncertain.isNotEmpty()) {
            return RetryReview("上次可能已执行操作。请先核对以下记录，再单独发送尚未完成的部分。",
                uncertain.map { items ->
                    val name = items.firstNotNullOfOrNull { it.toolName } ?: "未知工具"
                    val status = when (items.lastOrNull { it.type == RunEventType.TOOL_ITEM_COMPLETED }?.success) {
                        true -> "已执行"
                        false -> "返回失败，需核对是否部分完成"
                        null -> "结果待核对"
                    }
                    "$name · $status"
                })
        }
        // A stale disconnect notice must never relaunch a run that completed in the service.
        val expected = when (state) {
            RunState.FAILED -> RunEventType.RUN_FAILED
            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
            RunState.INTERRUPTED -> RunEventType.RUN_INTERRUPTED
            RunState.SUCCEEDED -> if (notice == SystemNoticeCode.EmptyResult) RunEventType.RUN_SUCCEEDED
                else return RetryReview("原任务已完成。请先核对原任务结果，避免重复执行。")
            else -> return RetryReview.UNKNOWN
        }
        if (facts.lastOrNull { it.type in terminalEvents }?.type != expected) return RetryReview.UNKNOWN
        if (facts.any { it.type in setOf(RunEventType.PLAN_UPDATED, RunEventType.GOAL_UPDATED,
                RunEventType.NOTEPAD_UPDATED, RunEventType.WORKFLOW_UPDATE_STARTED) }
        ) return RetryReview("上次已更新任务状态。请先核对任务进度，再从未完成的步骤继续。")
        return null
    }

    private val terminalEvents = setOf(RunEventType.RUN_FAILED, RunEventType.RUN_CANCELLED,
        RunEventType.RUN_INTERRUPTED, RunEventType.RUN_SUCCEEDED)
}
