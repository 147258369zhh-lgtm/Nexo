package io.github.mangi.nexo.data.repository

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.fork.conversations.ConversationExtensionDao
import io.github.mangi.nexo.fork.conversations.IDLE_ARCHIVE_REASON
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class ArchiveEntryType { Conversation, Meeting }
data class ArchiveEntry(
    val id: String,
    val type: ArchiveEntryType,
    val title: String,
    val archivedAt: Long,
    val preview: String,
    val detail: String,
) { val key: String get() = "${type.name}:$id" }
data class ArchivePage(val entries: List<ArchiveEntry>, val hasMore: Boolean)

/** Searches every archived owner as necessary, returning at most one bounded page, never full transcripts. */
abstract class ConversationArchiveStore<DB : RoomDatabase>(
    private val databaseFor: (Context) -> DB,
    private val conversationDao: (DB) -> ConversationDao,
    private val extensionDao: (DB) -> ConversationExtensionDao,
) {
    protected abstract suspend fun archivedMeetings(
        context: Context, before: Long?, afterId: String, query: String, limit: Int,
    ): List<ArchiveEntry>

    suspend fun page(context: Context, query: String, type: ArchiveEntryType?, after: ArchiveEntry?, limit: Int = 40): ArchivePage = withContext(Dispatchers.IO) {
        val size = limit.coerceIn(1, 80)
        val term = query.trim().take(256)
        val entries = mutableListOf<ArchiveEntry>()
        if (type == null || type == ArchiveEntryType.Conversation) {
            val database = databaseFor(context)
            val extensions = extensionDao(database)
            val conversations = conversationDao(database)
            val search = ConversationSearchRepository(database, conversations)
            var before = after?.archivedAt
            var afterId = after?.takeIf { it.type == ArchiveEntryType.Conversation }?.id.orEmpty()
            var includeSame = after == null || after.type == ArchiveEntryType.Conversation
            var found = 0
            while (found < size + 1) {
                currentCoroutineContext().ensureActive()
                val owners = extensions.archivedPage(before, afterId, includeSame, 40)
                if (owners.isEmpty()) break
                val identities = conversations.archiveIdentities(owners.map { it.conversationId }).associateBy { it.id }
                val titleMatches = identities.values.filter { it.title.contains(term, ignoreCase = true) }.map { it.id }.toSet()
                val contentMatches = if (term.isEmpty()) emptySet() else search.searchArchivedIds(
                    term, owners.map { it.conversationId }.filter { it !in titleMatches && it in identities })
                for (owner in owners) {
                    val identity = identities[owner.conversationId] ?: continue
                    if (term.isNotEmpty() && identity.id !in titleMatches && identity.id !in contentMatches) continue
                    val folder = owner.folderId?.let { extensions.folder(it)?.name }
                    entries += ArchiveEntry(identity.id, ArchiveEntryType.Conversation, identity.title,
                        checkNotNull(owner.archivedAt), conversations.archivePreview(identity.id).orEmpty(),
                        listOfNotNull(if (owner.archiveReason == IDLE_ARCHIVE_REASON) "自动归档" else "手动归档", folder?.let { "目录：$it" }).joinToString(" · "))
                    if (++found >= size + 1) break
                }
                if (owners.size < 40) break
                before = owners.last().archivedAt
                afterId = owners.last().conversationId
                includeSame = true
            }
        }
        if (type == null || type == ArchiveEntryType.Meeting) {
            val afterId = after?.takeIf { it.type == ArchiveEntryType.Meeting }?.id.orEmpty()
            entries += archivedMeetings(context, after?.archivedAt, afterId, term, size + 1)
        }
        archivePage(entries, size)
    }
}

internal fun archivePage(entries: List<ArchiveEntry>, size: Int): ArchivePage {
    // Stable sort preserves each DAO's SQLite BINARY ID order for equal timestamps.
    // A Kotlin UTF-16 tie-break would disagree with the SQL cursor for supplementary characters.
    val sorted = entries.sortedWith(compareByDescending<ArchiveEntry> { it.archivedAt }.thenBy { it.type.ordinal })
    return ArchivePage(sorted.take(size), sorted.size > size)
}
