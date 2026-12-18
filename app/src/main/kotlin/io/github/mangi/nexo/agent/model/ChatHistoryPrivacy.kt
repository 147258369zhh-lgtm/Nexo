package io.github.mangi.nexo.agent.model

/** Android adapter for legacy privacy classification and the model-owned history projection. */
internal object ChatHistoryPrivacy {
    fun cloudHistory(history: List<ConversationMessage>) = project(history, embedded = false)

    fun restoreFromJournal(
        history: List<ConversationMessage>,
        journal: List<ConversationMessage>,
    ): List<ConversationMessage> = ModelChatHistoryPrivacy.restoreFromJournal(
        history, journal, AuxiliaryHistoryPrivacy::legacyUserRequiresDevice,
    )

    fun project(
        history: List<ConversationMessage>,
        embedded: Boolean,
    ): List<ConversationMessage> = ModelChatHistoryPrivacy.project(
        history, embedded, AuxiliaryHistoryPrivacy::legacyUserRequiresDevice,
    )
}
