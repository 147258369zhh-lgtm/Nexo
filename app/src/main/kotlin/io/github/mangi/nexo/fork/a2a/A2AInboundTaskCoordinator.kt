package io.github.mangi.nexo.fork.a2a

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentExecutionPort
import io.github.mangi.nexo.agent.runtime.AgentRuntimeClient
import io.github.mangi.nexo.core.AndroidAgentLogger

internal fun inboundTaskHandler(context: Context, dao: A2ADao): PersistentA2AInboundTaskHandler {
    val app = context.applicationContext
    val executor = AgentRuntimeA2AInboundExecutor(
        taskState = { dao.inboundTask(it)?.state },
        runRequest = { AgentExecutionPort.run(app, it, onEvent = {}) },
        completed = { AgentRuntimeClient(app, AndroidAgentLogger).queryCompletedRuns(it) },
        cancelRun = { AgentRuntimeClient(app, AndroidAgentLogger).cancelRun(it) },
        logger = AndroidAgentLogger,
    )
    return PersistentA2AInboundTaskHandler(dao, executor)
}

internal fun A2AInboundApprovalRepository(context: Context): A2AInboundApprovalRepository {
    val app = context.applicationContext
    val dao = A2ADatabase.get(app).dao()
    return A2AInboundApprovalRepository(
        dao = dao,
        currentAccess = { A2AAccessPolicyStore(app).accessFor(it) },
        createHandler = { inboundTaskHandler(app, dao) },
    )
}
