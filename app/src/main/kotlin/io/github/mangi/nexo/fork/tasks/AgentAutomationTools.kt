package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.agent.model.AgentToolSchema

internal val automationDispatch = AutomationDispatch(
    refreshNextDeadline = AgentTaskWorkScheduler::refreshNextDeadline,
    checkNow = AgentTaskWorkScheduler::checkNow,
    dispatchReady = AgentTaskWorkScheduler::dispatchReady,
)

internal val AgentAutomationTools = AutomationToolHandler(
    storage = ::openAutomationStore,
    dispatch = automationDispatch,
    preview = { AutomationDryRunEngine(it) },
    traceHistory = TaskExecutionTrace,
    hasUsageAccess = { AutomationTriggers.hasUsageAccess(it) },
    functionSchema = AgentToolSchema::function,
)
