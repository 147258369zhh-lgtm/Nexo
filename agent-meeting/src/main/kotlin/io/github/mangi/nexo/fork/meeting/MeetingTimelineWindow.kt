package io.github.mangi.nexo.fork.meeting

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.nexo.data.repository.ConversationAttachments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** A per-reader window. The export, model history and task handoff paths always use the original rows. */
class MeetingTimelineWindow internal constructor(private val store: MeetingStore<*>) {
    companion object {
        const val PAGE_SIZE = 72
        // Bound live rows without shifting Markdown block offsets while text is appended.
        const val LIVE_PREVIEW = 65_536
        private const val PAGE_CHARS = 512_000
        private const val LIVE_INTERVAL_MS = 250L
    }

    // Keep a single long final answer intact, even when it alone exceeds the target page size.
    private fun pageEdge(rows: List<MeetingRowSize>): Int {
        var total = 0L
        var first = 0
        for ((index, row) in rows.withIndex()) {
            total += row.chars
            if (index > 0 && total > PAGE_CHARS) break
            first = row.position
        }
        return first
    }

    fun observe(context: Context, roomId: String, before: Int? = null): Flow<MeetingRoomUiState?> = flow {
        val (db, dao) = store.storage(context)
        var cachedEvents: List<MeetingEventEntity> = emptyList()
        var attachments: Map<String, ConversationAttachments> = emptyMap()
        db.invalidationTracker.createFlow("meeting_rooms", "meeting_participants", "meeting_messages", "meeting_tasks", "meeting_events")
            .conflate().collect {
                val state = db.withTransaction {
                    val room = dao.room(roomId) ?: return@withTransaction null
                    val live = room.status == MeetingRoomStatus.RUNNING
                    val latestUser = dao.latestUser(roomId)
                    val since = latestUser?.createdAt ?: Long.MIN_VALUE
                    // Keep a page on each side of the reading anchor. A long-running meeting can add
                    // thousands of new records while the user is reading an earlier page.
                    val latest = dao.maxMessageSortIndex(roomId)
                    val anchor = before?.takeIf { it in 1..latest }
                    val first = pageEdge(dao.pageSizes(roomId, anchor ?: Int.MAX_VALUE, PAGE_SIZE, live, LIVE_PREVIEW))
                    val end = if (anchor == null) latest else pageEdge(dao.nextPageSizes(roomId, anchor, PAGE_SIZE, live, LIVE_PREVIEW))
                    val events = dao.visibleEvents(roomId, first, end, since)
                    val input = events.filter { it.type.startsWith("message_attachments:") }
                    if (cachedEvents != input) {
                        attachments = store.decodeMessageAttachments(context, input)
                        cachedEvents = input
                    }
                    val messages = dao.visibleMessages(roomId, first, end, live, LIVE_PREVIEW)
                    val currentRound = latestUser?.sortIndex ?: -1
                    val outsideSummary = if (end < latest || (first > currentRound && messages.none { it.authorType == MeetingAuthorType.HOST })) {
                        dao.latestSummary(roomId, currentRound)
                    } else null
                    MeetingRoomSnapshot(
                        room, dao.participants(roomId), messages,
                        dao.visibleTasks(roomId, since), events, attachments,
                    ).toUiState().copy(latestUser = latestUser, offscreenSummary = outsideSummary, latestSortIndex = latest)
                }
                emit(state)
                // Delay after emission, not a debounce. Continuous traffic must still make progress.
                if (state?.isRunning == true) delay(LIVE_INTERVAL_MS)
            }
    }.distinctUntilChanged().flowOn(Dispatchers.IO).conflate()
}
