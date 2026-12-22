package io.github.mangi.nexo.ui.app

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeConversationSelectionTest {
    @Test fun cachedEntryReadsCurrentChatAndDropsDecisionsOnNewChatOrMeeting() {
        val selectedConversationId = mutableStateOf<String?>("old")
        val selected = derivedStateOf { selectedConversationId.value }
        val entry = { room: String? -> homeConversationSelection(selected, room) }
        assertEquals(HomeConversationSelection("old", "old"), entry(null))
        selectedConversationId.value = null
        assertEquals(HomeConversationSelection(null, null), entry(null))
        selectedConversationId.value = "new"
        assertEquals(HomeConversationSelection("new", "new"), entry(null))
        assertEquals(HomeConversationSelection("new", null), entry("meeting"))
    }
}
