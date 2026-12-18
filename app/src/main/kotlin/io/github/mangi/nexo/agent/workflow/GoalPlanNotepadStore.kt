package io.github.mangi.nexo.agent.workflow

import android.content.Context
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.data.repository.NexoExecutionStore

/** Android host singleton binding [WorkflowStoreEngine] to app storage and [NexoExecutionStore] budget checks. */
internal class GoalPlanNotepadStore private constructor(private val appContext: Context) : WorkflowStoreEngine(
    filesDir = appContext.filesDir,
    hasRemainingGoalBudget = { goal, next ->
        val session = NexoRunMapper.canonicalSessionId(goal.sessionId.value)
        val used = NexoExecutionStore.get(appContext).goalUsage(session, goal.goalId, next.costCurrency)
        used.remaining(next) != null
    },
) {
    companion object {
        @Volatile private var instance: GoalPlanNotepadStore? = null

        fun get(context: Context): GoalPlanNotepadStore = synchronized(this) {
            val app = context.applicationContext
            instance?.takeIf { it.appContext === app } ?: GoalPlanNotepadStore(app).also { instance = it }
        }
    }
}
