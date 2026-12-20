package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import io.github.mangi.nexo.fork.a2a.A2AHttpClient
import io.github.mangi.nexo.fork.a2a.A2AMessage
import io.github.mangi.nexo.fork.a2a.A2APart
import io.github.mangi.nexo.fork.a2a.A2ARole
import io.github.mangi.nexo.fork.a2a.A2ATask
import io.github.mangi.nexo.fork.a2a.A2ATaskState
import io.github.mangi.nexo.fork.a2a.a2aPeerPolicyForManualEndpoint
import io.github.mangi.nexo.fork.a2a.resultText
import io.github.mangi.nexo.fork.a2a.A2ADao
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** One durable task owner. A restarted run follows its receipt instead of sending a second prompt. */
class RemoteTaskExecution(
    private val dao: A2ADao,
    private val taskDao: AgentTaskDao,
    private val a2aPollAttempts: Int,
    private val a2aPollIntervalMillis: Long,
    private val a2aRemoteWaitMillis: Long,
    private val repositoryFor: (A2AHttpClient, A2AAgentEntity) -> A2AAgentRepository,
) {
    suspend fun readDispatchReceipt(run: AgentTaskRunEntity): AgentTaskA2ADispatchReceipt? {
        val binding = run.a2aBinding()
        val agentId = binding.agentId ?: return null
        val receipt = dao.task(AgentTaskA2AIds.localTaskId(run.id)) ?: return null
        if (receipt.agentId != agentId || dao.agent(agentId)?.enabled != true) return null
        val taskId = receipt.remoteTaskId?.takeIf(String::isNotBlank) ?: return null
        return AgentTaskA2ADispatchReceipt(taskId, receipt.remoteContextId)
    }

    suspend fun execute(request: AgentTaskExecutionRequest): AgentTaskExecutionResult {
        val agent = dao.agent(request.targetId)
            ?: return AgentTaskExecutionResult.Failed("A2A_AGENT_MISSING", "A2A Agent 不存在")
        if (!agent.enabled) {
            return AgentTaskExecutionResult.Failed("A2A_AGENT_DISABLED", "A2A Agent 已停用")
        }
        val run = taskDao.run(request.taskRunId)
            ?: return AgentTaskExecutionResult.Failed("A2A_RUN_MISSING", "任务记录不存在")
        val binding = run.a2aBinding()
        if (binding.agentId != null && binding.agentId != agent.id) {
            return AgentTaskExecutionResult.Failed(
                "A2A_AGENT_CHANGED",
                "该运行已绑定其他 A2A Agent，未向新目标重新派发",
            )
        }
        val httpClient = A2AHttpClient(a2aPeerPolicyForManualEndpoint(agent.endpointUrl))
        try {
            val repository = repositoryFor(httpClient, agent)
            val localTaskId = AgentTaskA2AIds.localTaskId(run.id)
            val continuation = request.continuationInput?.takeIf(String::isNotBlank)
            if (binding.isBound) {
                // Restarts and resumes always query the original remote task instead of re-prompting.
                return followRemoteA2ATask(
                    run = run,
                    binding = binding,
                    agent = agent,
                    repository = repository,
                    continuation = continuation,
                    localTaskId = localTaskId,
                )
            }
            if (binding.hasDispatchIntent) {
                return AgentTaskExecutionResult.Failed(
                    "A2A_DISPATCH_UNKNOWN",
                    "上一次派发结果未知，已保留消息 ID ${binding.messageId}；不会自动重放，请先在 A2A 页面核对远端任务",
                )
            }
            val messageId = AgentTaskA2AIds.messageId(run.id, AgentTaskA2AIds.INITIAL_MESSAGE_SEQ)
            if (!taskDao.recordA2ADispatchIntent(
                    runId = run.id,
                    agentId = agent.id,
                    messageId = messageId,
                    messageSeq = AgentTaskA2AIds.INITIAL_MESSAGE_SEQ,
                    now = System.currentTimeMillis(),
                )
            ) {
                return AgentTaskExecutionResult.Failed("A2A_DISPATCH_SKIPPED", "任务状态已变化，未向远端派发")
            }
            val response = try {
                repository.sendMessage(
                    agentId = agent.id,
                    message = A2AMessage(
                        messageId = messageId,
                        role = A2ARole.USER,
                        parts = listOf(A2APart(text = request.resumePrompt())),
                    ),
                    clientTaskId = localTaskId,
                    returnImmediately = true,
                    preventReplay = true,
                    onTaskReceived = { task ->
                        check(taskDao.bindA2ARemoteTask(run.id, agent.id, task.id, task.contextId, System.currentTimeMillis())) {
                            "A2A_RECEIPT_STALE"
                        }
                    },
                )
            } catch (failure: Exception) {
                failure.rethrowIfStopped()
                return AgentTaskExecutionResult.Failed(
                    "A2A_DISPATCH_UNKNOWN",
                    "A2A 派发结果未知（${failure.message ?: failure.javaClass.simpleName}），未自动重试",
                )
            }
            val initialTask = response.task
            if (initialTask == null) {
                val reply = response.message
                    ?: return AgentTaskExecutionResult.Failed("A2A_EMPTY_RESPONSE", "A2A Agent 返回空响应")
                return AgentTaskExecutionResult.Succeeded(
                    resultRef = "a2a:${reply.messageId}",
                    output = reply.parts.mapNotNull(A2APart::text).joinToString("\n"),
                )
            }
            val accepted = taskDao.bindA2ARemoteTask(
                runId = run.id,
                agentId = agent.id,
                remoteTaskId = initialTask.id,
                contextId = initialTask.contextId,
                now = System.currentTimeMillis(),
            )
            if (!accepted) return AgentTaskExecutionResult.Failed(
                "A2A_DISPATCH_UNKNOWN", "远端回执与当前任务不一致，未自动重试",
            )
            return followRemoteA2ATask(
                run = run,
                binding = binding.copy(
                    agentId = agent.id,
                    taskId = initialTask.id,
                    contextId = initialTask.contextId ?: binding.contextId,
                    messageId = messageId,
                    messageSeq = AgentTaskA2AIds.INITIAL_MESSAGE_SEQ,
                ),
                agent = agent,
                repository = repository,
                continuation = null,
                localTaskId = localTaskId,
                initialTask = initialTask,
            )
        } finally { httpClient.close() }
    }

    /**
     * Follows one bound remote task. While it is still working the logical run is parked in
     * WAITING_REMOTE with its binding intact; the original prompt is never sent again.
     */
    private suspend fun followRemoteA2ATask(
        run: AgentTaskRunEntity,
        binding: AgentTaskA2ABinding,
        agent: A2AAgentEntity,
        repository: A2AAgentRepository,
        continuation: String?,
        localTaskId: String,
        initialTask: A2ATask? = null,
    ): AgentTaskExecutionResult {
        val remoteTaskId = binding.taskId
            ?: return AgentTaskExecutionResult.Failed("A2A_TASK_UNBOUND", "远端任务绑定缺失")
        if (continuation != null) {
            val nextSeq = binding.messageSeq + 1
            val messageId = AgentTaskA2AIds.messageId(run.id, nextSeq)
            if (!taskDao.recordA2AContinuationIntent(
                    runId = run.id,
                    agentId = agent.id,
                    remoteTaskId = remoteTaskId,
                    messageId = messageId,
                    expectedSeq = binding.messageSeq,
                    messageSeq = nextSeq,
                    now = System.currentTimeMillis(),
                )
            ) {
                return AgentTaskExecutionResult.Failed(
                    "A2A_CONTINUATION_STALE",
                    "任务状态已变化，补充输入未提交",
                )
            }
            try {
                repository.sendMessage(
                    agentId = agent.id,
                    message = A2AMessage(
                        messageId = messageId,
                        role = A2ARole.USER,
                        parts = listOf(A2APart(text = continuation)),
                        contextId = binding.contextId,
                        taskId = remoteTaskId,
                    ),
                    clientTaskId = localTaskId,
                    returnImmediately = true,
                    preventReplay = true,
                )
            } catch (failure: Exception) {
                failure.rethrowIfStopped()
                return AgentTaskExecutionResult.Failed(
                    "A2A_CONTINUATION_UNCONFIRMED",
                    "补充输入提交结果未知（${failure.message ?: failure.javaClass.simpleName}），未自动重放",
                )
            }
        }
        var task: A2ATask? = initialTask
        var polls = 0
        while (true) {
            if (task == null) {
                if (taskDao.run(run.id)?.state == AgentTaskState.CANCELED) {
                    try {
                        repository.cancelTask(agent.id, localTaskId)
                    } catch (failure: Exception) {
                        failure.rethrowIfStopped()
                        // The repository persists an unconfirmed cancel. The local fence is final.
                        return AgentTaskExecutionResult.Failed("A2A_CANCELED", "A2A task canceled locally")
                    }
                    return AgentTaskExecutionResult.Failed("A2A_CANCELED", "A2A task canceled locally")
                }
                task = try {
                    repository.getTask(agent.id, localTaskId)
                } catch (failure: Exception) {
                    failure.rethrowIfStopped()
                    // Reading a status has no external side effect, so keep the binding and retry later.
                    return AgentTaskExecutionResult.WaitingRemote(
                        delayMillis = a2aRemoteWaitMillis,
                        status = "QUERY_FAILED",
                        detail = failure.message ?: failure.javaClass.simpleName,
                    )
                }
            }
            val state = task.status.state
            if (state.isTerminal || state.isInterrupted) return task.toExecutionResult()
            if (polls >= a2aPollAttempts) {
                return AgentTaskExecutionResult.WaitingRemote(
                    delayMillis = a2aRemoteWaitMillis,
                    status = state.name,
                )
            }
            polls++
            delay(a2aPollIntervalMillis)
            task = null
        }
    }

    private fun A2ATask.toExecutionResult(): AgentTaskExecutionResult {
        val text = status.message?.parts?.mapNotNull(A2APart::text)?.joinToString("\n").orEmpty()
        return when (status.state) {
            A2ATaskState.COMPLETED -> AgentTaskExecutionResult.Succeeded(
                resultRef = "a2a:$id",
                output = resultText(),
            )
            A2ATaskState.INPUT_REQUIRED ->
                AgentTaskExecutionResult.InputRequired(text.ifBlank { "远端 Agent 请求补充输入" })
            A2ATaskState.AUTH_REQUIRED ->
                AgentTaskExecutionResult.AuthRequired(text.ifBlank { "远端 Agent 请求授权" })
            A2ATaskState.FAILED, A2ATaskState.CANCELED, A2ATaskState.REJECTED ->
                AgentTaskExecutionResult.Failed(
                    code = "A2A_${status.state.name}",
                    message = text.ifBlank { "A2A task ${status.state.name}" },
                )
            else -> AgentTaskExecutionResult.WaitingRemote(
                delayMillis = a2aRemoteWaitMillis,
                status = status.state.name,
            )
        }
    }

    private fun Exception.rethrowIfStopped() {
        if (this is CancellationException || this is InterruptedException || this is RunStopSignal) throw this
    }
}

/** Resolve the remote id against the same peer before asking its bound repository to cancel. */
suspend fun A2ADao.cancelBoundTask(
    agentId: String,
    remoteTaskId: String,
    repositoryFor: (A2AHttpClient, A2AAgentEntity) -> A2AAgentRepository,
) {
    val peer = agent(agentId) ?: return
    val local = taskByRemoteId(agentId, remoteTaskId) ?: return
    A2AHttpClient(a2aPeerPolicyForManualEndpoint(peer.endpointUrl)).use { client ->
        repositoryFor(client, peer).cancelTask(agentId, local.localId)
    }
}
