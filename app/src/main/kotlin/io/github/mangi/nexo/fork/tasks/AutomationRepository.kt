package io.github.mangi.nexo.fork.tasks

import android.content.Context

internal fun openAutomationStore(context: Context): AutomationEventStore {
    val db = AgentTaskDatabase.get(context)
    return AutomationEventStore(db, db.agentTaskDao(), db.triggerDao()) { AutomationRepository(db) }
}

/** Bind both DAOs to the same transaction owner and supply the runtime receipt codec. */
internal fun AutomationRepository(db: AgentTaskDatabase): AutomationRepository = AutomationRepository(
    db = db,
    tasks = db.agentTaskDao(),
    triggers = db.triggerDao(),
    syncActiveTriggerHints = AutomationEventIngress::syncActiveTriggerHints,
    readOutput = { context, id, taskRunId -> AgentTaskResultStore(context).read(id, taskRunId)?.content },
)
