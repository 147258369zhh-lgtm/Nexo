package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.data.db.NexoDatabase

internal fun currentTaskWakeupPlan(context: Context): TaskWakeupPlan =
    TaskWakeupLadder.lastPlan() ?: TaskWakeupLadder.resolve(context)

internal val TaskExecutionTrace = TaskExecutionHistory(
    storage = ::openAutomationStore,
    receipts = { AgentTaskResultStore(it) },
    wakeupPlan = ::currentTaskWakeupPlan,
    openCore = { NexoDatabase.get(it) },
    conversations = { it.conversationDao() },
)
