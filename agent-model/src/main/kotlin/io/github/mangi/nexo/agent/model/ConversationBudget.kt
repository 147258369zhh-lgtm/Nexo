package io.github.mangi.nexo.agent.model

data class ContextMessageDemotion(
    val messages: List<ConversationMessage>,
    val demotedCount: Int,
)

object ConversationBudget {
    fun estimateMessages(messages: List<ConversationMessage>): Int = messages.sumOf {
        AgentModelContextBudgetPolicy.estimateMessage(AgentConversationCodec.toJsonObject(it))
    }

    fun demoteOversizedToolResults(
        messages: List<ConversationMessage>,
        maxCharsPerResult: Int = 12_000,
    ): ContextMessageDemotion {
        val demoted = AgentModelContextBudgetPolicy.demoteOversizedToolResults(
            messages = messages,
            maxCharsPerResult = maxCharsPerResult,
            role = ConversationMessage::role,
            content = ConversationMessage::content,
            toolCallId = ConversationMessage::toolCallId,
            replaceContent = { message, content ->
                message.copy(content = content, contentJson = "", reasoningContent = "")
            },
        )
        return ContextMessageDemotion(demoted.messages, demoted.demotedCount)
    }

    fun chunk(
        messages: List<ConversationMessage>,
        maxInputTokens: Int,
        asSummaryData: Boolean = false,
    ): List<List<ConversationMessage>> = AgentModelContextBudgetPolicy.chunk(
        messages = messages,
        maxInputTokens = maxInputTokens,
        asSummaryData = asSummaryData,
        estimateMessages = ::estimateMessages,
        serializeMessage = { AgentConversationCodec.toJsonObject(it).toString() },
        sourceReference = ::sourceReference,
        fragmentMessage = { content -> ConversationMessage("assistant", content) },
    )

    fun sourceReference(message: ConversationMessage): String = AgentModelContextBudgetPolicy.sourceReference(
        messageId = message.messageId,
        role = message.role,
        content = message.content,
        contentJson = message.contentJson,
        reasoningContent = message.reasoningContent,
    )
}
