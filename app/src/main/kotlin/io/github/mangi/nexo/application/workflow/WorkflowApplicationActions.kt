package io.github.mangi.nexo.application.workflow

import android.content.Context
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Application-layer boundary for user-initiated workflow state actions from UI surfaces. */
internal object WorkflowApplicationActions {
    suspend fun usage(context: Context, goal: GoalSpec) = withContext(Dispatchers.IO) {
        NexoExecutionStore.get(context.applicationContext).goalUsage(
            NexoRunMapper.canonicalSessionId(goal.sessionId.value), goal.goalId, goal.budget.costCurrency,
        )
    }

    suspend fun discardConfirmed(context: Context, snapshot: WorkflowSnapshot) = withContext(Dispatchers.IO) {
        val plan = snapshot.checklist ?: return@withContext false
        GoalPlanNotepadStore.get(context.applicationContext)
            .discardChecklist(snapshot.scopeId, plan.planId.value, plan.revision)
    }

    suspend fun setMode(context: Context, scopeId: String, mode: WorkflowMode): WorkflowSnapshot = withContext(Dispatchers.IO) {
        GoalPlanNotepadStore.get(context.applicationContext).setMode(scopeId, mode)
    }
}
