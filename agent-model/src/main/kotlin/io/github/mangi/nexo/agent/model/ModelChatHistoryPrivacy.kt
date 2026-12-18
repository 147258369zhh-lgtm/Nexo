package io.github.mangi.nexo.agent.model

/** Model-owned history privacy projection. The host supplies only the legacy-message predicate. */
object ModelChatHistoryPrivacy {
    fun cloudHistory(history: List<ConversationMessage>, legacyRestricted: (ConversationMessage) -> Boolean) =
        project(history, embedded = false, legacyRestricted)

    fun restoreFromJournal(
        history: List<ConversationMessage>,
        journal: List<ConversationMessage>,
        legacyRestricted: (ConversationMessage) -> Boolean,
    ): List<ConversationMessage> {
        if (journal.isEmpty() || history === journal) return history
        val localIndexes = localIndexes(journal, legacyRestricted)
        if (localIndexes.isEmpty()) return history
        val privateRuns = mutableSetOf<String>()
        val privateIds = mutableSetOf<String>()
        val anonymous = mutableSetOf<ConversationMessage>()
        localIndexes.forEach { index ->
            val entry = journal[index]
            if (entry.historyRunId.isNotEmpty()) privateRuns += entry.historyRunId
            if (entry.messageId.isNotEmpty()) privateIds += entry.messageId else anonymous += entry
        }
        return history.map { entry ->
            if (entry.historyRunId in privateRuns || entry.messageId in privateIds || entry in anonymous) {
                entry.copy(onDeviceOnly = true)
            } else entry
        }
    }

    fun project(
        history: List<ConversationMessage>,
        embedded: Boolean,
        legacyRestricted: (ConversationMessage) -> Boolean,
    ): List<ConversationMessage> {
        if (history.isEmpty()) return history
        val localIndexes = localIndexes(history, legacyRestricted)
        if (localIndexes.isEmpty()) return history
        return history.mapIndexedNotNull { index, message ->
            when {
                index !in localIndexes -> message
                embedded -> message.copy(onDeviceOnly = true)
                else -> null
            }
        }
    }

    private fun localIndexes(
        history: List<ConversationMessage>,
        legacyRestricted: (ConversationMessage) -> Boolean,
    ): Set<Int> = AgentHistoryPrivacyProjection.localEntryIndexes(
        entries = history.map { message ->
            AgentHistoryPrivacyEntry(
                messageId = message.messageId,
                historyRunId = message.historyRunId,
                role = message.role,
                onDeviceOnly = message.onDeviceOnly,
                contextSummary = message.contextSummary,
            )
        },
        legacyRestrictedUserIndexes = history.mapIndexedNotNull { index, message ->
            index.takeIf { message.onDeviceOnly == null && message.role == "user" && legacyRestricted(message) }
        }.toSet(),
    )
}
