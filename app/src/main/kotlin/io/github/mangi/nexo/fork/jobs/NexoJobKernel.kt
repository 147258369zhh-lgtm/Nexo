package io.github.mangi.nexo.fork.jobs

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.agent.runtime.AndroidRunGateway
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AHttpClient
import io.github.mangi.nexo.fork.a2a.a2aPeerPolicyForManualEndpoint
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.zhh_lgtm.nexo.kernel.api.RunCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal fun jobKernelForContext(
    context: Context,
    clock: () -> Long = System::currentTimeMillis,
    remoteCanceller: (suspend (String, String) -> Unit)? = null,
): NexoJobKernel {
    val app = context.applicationContext ?: context
    val dao = NexoAutomationDatabase.get(app).jobKernelDao()
    val runtimeClient = AgentRuntimeClient(app, AndroidAgentLogger)
    val resolvedRemoteCanceller: suspend (String, String) -> Unit = remoteCanceller ?: { agentId, remoteTaskId ->
        cancelRemoteA2ATask(app, agentId, remoteTaskId)
    }
    return NexoJobKernel(
        store = RoomJobKernelStore(dao),
        clock = clock,
        runtimeCanceller = { runId ->
            runCatching {
                AndroidRunGateway.get(app).command(
                    NexoRunMapper.canonicalRunId(runId),
                    RunCommand.Cancel("job_canceled"),
                )
            }
            runCatching { runtimeClient.cancelRunSuspend(runId) }
        },
        remoteCanceller = resolvedRemoteCanceller,
        reportFailure = { action, error -> AndroidAgentLogger.warn("$action: type=${error.safeLogType()}") },
    )
}

private suspend fun cancelRemoteA2ATask(app: Context, agentId: String, remoteTaskId: String) {
    withContext(Dispatchers.IO) {
        val dao = A2ADatabase.get(app).dao()
        val agent = dao.agent(agentId) ?: return@withContext
        val client = A2AHttpClient(a2aPeerPolicyForManualEndpoint(agent.endpointUrl))
        try {
            val repository = A2AAgentRepository(context = app, client = client, dao = dao)
            withTimeout(5_000L) { repository.cancelTask(agent.id, remoteTaskId) }
        } finally {
            client.close()
        }
    }
}
