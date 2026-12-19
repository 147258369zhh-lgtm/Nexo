package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.fork.a2a.A2AInboundText.toTaskState
import kotlinx.serialization.decodeFromString

/** Projects durable task rows into the public protocol. Local approval metadata never leaves the device. */
class A2AInboundTaskReader(private val dao: A2ADao) {
    suspend fun savedAnswer(taskId: String): String? =
        dao.inboundArtifacts(taskId)
            .asSequence()
            .mapNotNull { row -> runCatching { A2A_JSON.decodeFromString<A2AArtifact>(row.rawJson) }.getOrNull() }
            .flatMap { artifact -> artifact.parts.asSequence() }
            .mapNotNull(A2APart::text)
            .firstOrNull { it.isNotBlank() }
            ?.trim()

    suspend fun toTask(task: A2AInboundTaskEntity, historyLength: Int?): A2ATask {
        val artifacts = if (task.state != A2ATaskState.COMPLETED.name) emptyList()
        else dao.inboundArtifacts(task.taskId).mapNotNull { artifact ->
            runCatching { A2A_JSON.decodeFromString<A2AArtifact>(artifact.rawJson) }.getOrNull()
        }
        val history = buildList {
            add(
                A2AMessage(
                    messageId = task.requestMessageId,
                    role = A2ARole.USER,
                    contextId = task.contextId,
                    taskId = task.taskId,
                    parts = listOf(A2APart(text = task.prompt, mediaType = "text/plain")),
                ),
            )
            dao.inboundContinuations(task.taskId).forEach { continuation ->
                val input = continuation.input.trim()
                if (input.isNotEmpty()) {
                    add(
                        A2AMessage(
                            messageId = continuation.messageId,
                            role = A2ARole.USER,
                            contextId = task.contextId,
                            taskId = task.taskId,
                            parts = listOf(A2APart(text = input, mediaType = "text/plain")),
                        ),
                    )
                }
            }
            task.answer?.takeIf(String::isNotBlank)?.let { answer ->
                add(
                    A2AMessage(
                        messageId = "${task.taskId}-answer",
                        role = A2ARole.AGENT,
                        contextId = task.contextId,
                        taskId = task.taskId,
                        parts = listOf(A2APart(text = answer, mediaType = "text/plain")),
                    ),
                )
            }
        }.let { all ->
            val limit = historyLength?.coerceAtLeast(0)
            if (limit == null || all.size <= limit) all else all.takeLast(limit)
        }
        val statusMessage = task.statusMessage?.takeIf(String::isNotBlank)?.let { message ->
            A2AMessage(
                messageId = "${task.taskId}-status",
                role = A2ARole.AGENT,
                contextId = task.contextId,
                taskId = task.taskId,
                parts = listOf(A2APart(text = message, mediaType = "text/plain")),
            )
        }
        return A2ATask(
            id = task.taskId,
            contextId = task.contextId,
            status = A2ATaskStatus(state = task.state.toTaskState(), message = statusMessage),
            artifacts = artifacts,
            history = history,
        )
    }
}
