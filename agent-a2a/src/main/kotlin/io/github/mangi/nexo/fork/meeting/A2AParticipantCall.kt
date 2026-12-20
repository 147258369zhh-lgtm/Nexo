package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.fork.a2a.A2ADao
import io.github.mangi.nexo.fork.a2a.A2AAgentRepository
import io.github.mangi.nexo.fork.a2a.A2AMessage
import io.github.mangi.nexo.fork.a2a.A2APart
import io.github.mangi.nexo.fork.a2a.A2ARole
import io.github.mangi.nexo.fork.a2a.A2ATask
import io.github.mangi.nexo.fork.a2a.A2ATaskState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The caller holds the remote binding until this call finishes its bounded cleanup. */
suspend fun A2AAgentRepository.completeParticipantCall(
    dao: A2ADao,
    agentId: String,
    localTaskId: String,
    prompt: String,
    logger: AgentLogger,
): String {
    try {
        val response = sendMessage(
            agentId = agentId,
            message = A2AMessage(messageId = localTaskId, role = A2ARole.USER, parts = listOf(A2APart(text = prompt))),
            clientTaskId = localTaskId,
            returnImmediately = true,
            preventReplay = true,
        )
        response.message?.let { message ->
            return message.parts.mapNotNull(A2APart::text).joinToString("\n").trim()
                .ifBlank { error("A2A 参与者返回空消息") }
        }
        var task = response.task ?: error("A2A 参与者未返回任务或消息")
        while (!task.status.state.isTerminal && !task.status.state.isInterrupted) {
            delay(2_000L)
            task = getTask(agentId, localTaskId)
        }
        return task.participantReply()
    } finally {
        withContext(NonCancellable) {
            // Cleanup is best effort. The persisted state is authoritative even after cancellation.
            try {
                withTimeout(5_000L) {
                    val persisted = dao.task(localTaskId)
                    val state = persisted?.state?.let { A2ATaskState.valueOf(it) }
                    if (persisted?.remoteTaskId != null && state != null && !state.isTerminal && !state.isInterrupted) {
                        cancelTask(agentId, localTaskId)
                    }
                }
            } catch (failure: Exception) {
                logger.warn("Meeting peer cancellation unconfirmed: type=${failure.javaClass.simpleName}")
            }
        }
    }
}

internal fun A2ATask.participantReply(): String {
    if (!status.state.isTerminal) {
        error("A2A 任务在等待窗口内未完成：${status.state.name}")
    }
    if (status.state != A2ATaskState.COMPLETED) {
        error("A2A 任务未成功：${status.state.name}")
    }
    return outputText().ifBlank { error("A2A 任务完成但没有文本结果") }
}

private fun A2ATask.outputText(): String = buildList {
    status.message?.parts?.mapNotNull(A2APart::text)?.let(::addAll)
    history.asReversed().firstOrNull { it.role == A2ARole.AGENT }
        ?.parts?.mapNotNull(A2APart::text)?.let(::addAll)
    artifacts.forEach { artifact ->
        artifact.parts.mapNotNull(A2APart::text).let(::addAll)
    }
}.distinct().joinToString("\n").trim()
