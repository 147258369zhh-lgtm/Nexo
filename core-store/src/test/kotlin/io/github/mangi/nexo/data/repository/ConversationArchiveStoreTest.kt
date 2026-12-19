package io.github.mangi.nexo.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationArchiveStoreTest {
    private fun entry(id: String, type: ArchiveEntryType, time: Long = 10) =
        ArchiveEntry(id, type, id, time, "", "")

    @Test fun equalTimestampKeepsSqlCursorOrderWithinEachSource() {
        val first = entry("\uE000", ArchiveEntryType.Conversation)
        val second = entry("\uD800\uDC00", ArchiveEntryType.Conversation)
        val meeting = entry("a", ArchiveEntryType.Meeting)
        val latest = entry("b", ArchiveEntryType.Meeting, 11)
        val items = listOf(first, second, latest, meeting)
        assertEquals(ArchivePage(listOf(latest, first), true), archivePage(items, 2))
        assertEquals(ArchivePage(listOf(latest, first, second, meeting), false), archivePage(items, 4))
    }
}
