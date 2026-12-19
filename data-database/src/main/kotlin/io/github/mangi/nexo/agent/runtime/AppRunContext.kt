package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.data.repository.NexoExecutionStore

fun NexoRunContextResolver(context: Context): NexoRunContextResolver {
    val app = context.applicationContext
    return NexoRunContextResolver(
        executionSnapshot = { GoalPlanNotepadStore.get(app).executionSnapshot(it) },
        goalUsage = { session, goal, currency -> NexoExecutionStore.get(app).goalUsage(session, goal, currency) },
        budgetFor = AgentRunResourceSettings::budgetFor,
    )
}
