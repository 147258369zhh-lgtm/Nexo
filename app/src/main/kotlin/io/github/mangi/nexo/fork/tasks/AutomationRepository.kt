package io.github.mangi.nexo.fork.tasks

/** Bind both DAOs to the same transaction owner and keep runtime receipts in the host. */
internal fun AutomationRepository(db: AgentTaskDatabase): AutomationRepository = AutomationRepository(
    db = db,
    tasks = db.agentTaskDao(),
    triggers = db.triggerDao(),
    syncActiveTriggerHints = AutomationEventIngress::syncActiveTriggerHints,
    readOutput = { context, id, taskRunId -> AgentTaskResultStore(context).read(id, taskRunId)?.content },
)
