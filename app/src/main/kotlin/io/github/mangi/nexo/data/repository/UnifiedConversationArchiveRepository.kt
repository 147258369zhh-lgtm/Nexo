package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.conversations.ConversationExtensionDatabase
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.meeting.MeetingDatabase
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object UnifiedConversationArchiveRepository : ConversationArchiveStore<NexoDatabase>(
    databaseFor = { NexoDatabase.get(it) },
    conversationDao = NexoDatabase::conversationDao,
    extensionDao = NexoDatabase::conversationExtensionDao,
) {
    override suspend fun archivedMeetings(
        context: Context, before: Long?, afterId: String, query: String, limit: Int,
    ): List<ArchiveEntry> =
        MeetingDatabase.get(context).meetingDao().archivedPage(before, afterId, true, query, limit).map { room ->
            ArchiveEntry(room.id, ArchiveEntryType.Meeting, room.title, room.archivedAt,
                room.preview, "${room.messageCount} 条消息")
        }

    suspend fun restore(context: Context, entry: ArchiveEntry) = withContext(Dispatchers.IO) {
        when (entry.type) {
            ArchiveEntryType.Conversation -> {
                check(NexoDatabase.get(context).conversationDao().conversationExists(entry.id)) { "会话不存在" }
                val database = ConversationExtensionDatabase.get(context)
                database.withTransaction {
                    checkNotNull(database.conversationExtensionDao().extension(entry.id)) { "归档记录不存在" }
                    ConversationExtensionRepository.restoreConversation(context, entry.id)
                }
            }
            ArchiveEntryType.Meeting -> {
                val database = MeetingDatabase.get(context)
                database.withTransaction {
                    checkNotNull(database.meetingDao().room(entry.id)) { "会议室不存在" }
                    MeetingRepository.setRoomArchived(context, entry.id, false)
                }
            }
        }
    }
}
