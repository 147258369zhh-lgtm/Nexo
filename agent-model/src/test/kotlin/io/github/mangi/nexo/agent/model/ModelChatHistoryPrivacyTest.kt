package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelChatHistoryPrivacyTest {
    private val unrestricted: (ConversationMessage) -> Boolean = { false }

    @Test fun cloudProjectionDropsOnlyExplicitLocalEntriesAndEmbeddedProjectionKeepsThemMarked() {
        val public = ConversationMessage("user", "public", messageId = "public")
        val local = ConversationMessage("user", "private", messageId = "private", historyRunId = "run", onDeviceOnly = true)
        val history = listOf(public, local)
        assertEquals(listOf(public), ModelChatHistoryPrivacy.project(history, embedded = false, unrestricted))
        assertEquals(listOf(public, local), ModelChatHistoryPrivacy.project(history, embedded = true, unrestricted))
        assertTrue(ModelChatHistoryPrivacy.project(history, embedded = true, unrestricted).last().onDeviceOnly == true)
    }

    @Test fun journalLocalIdsReapplyLocalityToACompactedHistory() {
        val journal = listOf(ConversationMessage("user", "private", messageId = "same", onDeviceOnly = true))
        val compacted = listOf(ConversationMessage("user", "private", messageId = "same"))
        assertEquals(true, ModelChatHistoryPrivacy.restoreFromJournal(compacted, journal, unrestricted).single().onDeviceOnly)
    }
}
