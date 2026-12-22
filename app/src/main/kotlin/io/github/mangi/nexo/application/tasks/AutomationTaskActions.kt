package io.github.mangi.nexo.application.tasks

import io.github.mangi.nexo.fork.tasks.AutomationMonitorService
import io.github.mangi.nexo.fork.tasks.automationDispatch
import io.github.mangi.nexo.fork.tasks.openAutomationStore
import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.fork.tasks.AgentTaskBackgroundExecutor
import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskRemoteCanceller
import io.github.mangi.nexo.fork.tasks.AgentTaskResultStore
import io.github.mangi.nexo.fork.tasks.AgentTaskRuntimeCanceller
import io.github.mangi.nexo.fork.tasks.AutomationDelivery
import io.github.mangi.nexo.fork.tasks.AutomationDryRunEngine
import io.github.mangi.nexo.fork.tasks.AutomationResultNotificationManager
import io.github.mangi.nexo.fork.tasks.TaskExecutionTrace
import io.github.mangi.nexo.fork.tasks.cancelRemoteA2ATask
import io.github.mangi.nexo.fork.tasks.DefaultAgentTaskRunner

internal val AutomationTaskActions = AutomationCommands(
    storage = ::openAutomationStore,
    dispatch = automationDispatch,
    coordinator = ::coordinator,
    resume = AgentTaskBackgroundExecutor::resumeWaiting,
    preview = { AutomationDryRunEngine(it) },
    history = TaskExecutionTrace,
    ensureMonitor = { AutomationMonitorService.ensureEnabledForEventTriggers(it) },
)

private fun coordinator(context: Context): AgentTaskCoordinator {
    val dao = AgentTaskDatabase.get(context).agentTaskDao()
    return AgentTaskCoordinator(
        dao, DefaultAgentTaskRunner(context),
        delivery = AutomationDelivery(dao, AutomationResultNotificationManager(context.applicationContext)),
        runtimeCanceller = AgentTaskRuntimeCanceller(AgentRuntimeClient(context, AndroidAgentLogger)::cancelRun),
        remoteCanceller = AgentTaskRemoteCanceller { agentId, remoteTaskId -> cancelRemoteA2ATask(context, agentId, remoteTaskId) },
        resultStore = AgentTaskResultStore(context),
        jobKernel = jobKernelForContext(context) { agentId, remoteTaskId ->
            cancelRemoteA2ATask(context, agentId, remoteTaskId)
        },
    )
}
