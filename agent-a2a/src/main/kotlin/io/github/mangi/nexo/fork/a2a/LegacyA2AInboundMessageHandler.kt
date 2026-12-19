package io.github.mangi.nexo.fork.a2a

import io.github.mangi.nexo.agent.model.ConversationMessage
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class LegacyA2AInboundMessageHandler(
    private val complete: (prompt: String, history: List<ConversationMessage>) -> String,
) : A2AInboundTaskHandler {
    override val persistentTasks: Boolean = false
    private val histories = ConcurrentHashMap<Pair<String, String>, MutableList<ConversationMessage>>()

    override suspend fun sendMessage(
        request: A2ASendMessageRequest,
        access: A2AToolAccess,
    ): A2ASendMessageResponse {
        val message = request.message
        if (message.role != A2ARole.USER) throw A2AProtocolException("Inbound messages must use ROLE_USER")
        val prompt = message.parts.mapNotNull(A2APart::text).joinToString("\n").trim()
        if (prompt.isBlank()) throw A2AProtocolException("Only non-empty text parts are supported")
        val contextId = message.contextId?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        val key = access.peerId to contextId
        val history = synchronized(histories) { histories[key].orEmpty().toList() }
        val answer = complete(prompt, history).trim()
        if (answer.isBlank()) throw A2AProtocolException("The local Agent returned an empty answer")
        synchronized(histories) {
            val turns = histories.computeIfAbsent(key) { mutableListOf() }
            turns += ConversationMessage(role = "user", content = prompt)
            turns += ConversationMessage(role = "assistant", content = answer)
            while (turns.size > 24) turns.removeAt(0)
            if (histories.size > 32) {
                histories.keys.take(histories.size - 32).forEach(histories::remove)
            }
        }
        return A2ASendMessageResponse(
            message = A2AMessage(
                messageId = UUID.randomUUID().toString(),
                role = A2ARole.AGENT,
                contextId = contextId,
                parts = listOf(A2APart(text = answer, mediaType = "text/plain")),
            ),
        )
    }

    override suspend fun getTask(taskId: String, historyLength: Int?): A2ATask =
        throw A2AProtocolException("Task polling is unavailable for the legacy handler")

    override suspend fun cancelTask(taskId: String): A2ATask =
        throw A2AProtocolException("Task cancellation is unavailable for the legacy handler")
}
