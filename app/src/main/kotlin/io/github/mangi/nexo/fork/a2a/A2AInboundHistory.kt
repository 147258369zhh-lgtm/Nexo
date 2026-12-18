package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.agent.model.ConversationMessage

private const val MAX_HISTORY_TASKS = 12
internal const val A2A_CONTINUATION_FALLBACK_PROMPT =
    "Authorization confirmed by the device owner. Continue the original task from the last " +
        "completed step. Do not repeat any tool call whose result already appears in the " +
        "conversation; an approval-pending call that is marked not executed may be retried once."

internal suspend fun A2ADao.inboundHistory(
    task: A2AInboundTaskEntity,
    followingUp: Boolean,
): List<ConversationMessage> =
    if (followingUp) historyFor(task) + continuationHistory(task) else historyFor(task)

private suspend fun A2ADao.historyFor(task: A2AInboundTaskEntity): List<ConversationMessage> =
    inboundTasksByContext(task.contextId)
        .filter { it.taskId != task.taskId && it.state == A2ATaskState.COMPLETED.name }
        .filter { !it.answer.isNullOrBlank() }
        .takeLast(MAX_HISTORY_TASKS)
        .flatMap { previous ->
            listOf(
                ConversationMessage(role = "user", content = previous.prompt),
                ConversationMessage(
                    role = "assistant",
                    content = previous.answer.orEmpty(),
                ),
            )
        }

/** Rebuilds the earlier user turns of the task; the newest continuation becomes the prompt. */
private suspend fun A2ADao.continuationHistory(
    task: A2AInboundTaskEntity,
): List<ConversationMessage> = buildList {
    add(ConversationMessage(role = "user", content = task.prompt))
    inboundContinuations(task.taskId)
        .filter { it.messageId != task.continuationMessageId }
        .map { it.input.trim().ifBlank { A2A_CONTINUATION_FALLBACK_PROMPT } }
        .forEach { input -> add(ConversationMessage(role = "user", content = input)) }
}
