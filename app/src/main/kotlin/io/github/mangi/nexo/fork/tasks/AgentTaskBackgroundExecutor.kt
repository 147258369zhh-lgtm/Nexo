package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.jobs.jobKernelForContext
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal val AgentTaskBackgroundExecutor = TaskResumption(
    tasks = { AgentTaskDatabase.get(it).agentTaskDao() },
    scheduler = { AgentTaskWorkScheduler },
    diagnostics = AppTaskSchedulerDiagnostics,
    logger = AndroidAgentLogger,
    coordinatorFor = { appContext ->
        val client = AgentRuntimeClient(appContext, AndroidAgentLogger)
        val dao = AgentTaskDatabase.get(appContext).agentTaskDao()
        AgentTaskCoordinator(
            dao = dao,
            delivery = AutomationDelivery(dao, AutomationResultNotificationManager(appContext)),
            runner = DefaultAgentTaskRunner(appContext),
            runtimeCanceller = AgentTaskRuntimeCanceller { id -> runInterruptible(Dispatchers.IO) { client.cancelRun(id) } },
            remoteCanceller = AgentTaskRemoteCanceller { agentId, remoteTaskId ->
                cancelRemoteA2ATask(appContext, agentId, remoteTaskId)
            },
            resultStore = AgentTaskResultStore(appContext),
            diagnostics = AppTaskSchedulerDiagnostics,
            jobKernel = jobKernelForContext(appContext) { agentId, remoteTaskId ->
                cancelRemoteA2ATask(appContext, agentId, remoteTaskId)
            },
        )
    },
)
