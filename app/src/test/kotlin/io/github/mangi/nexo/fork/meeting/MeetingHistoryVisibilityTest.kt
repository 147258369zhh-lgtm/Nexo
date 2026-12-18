package io.github.mangi.nexo.fork.meeting

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MeetingHistoryVisibilityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val dao get() = MeetingDatabase.get(context).meetingDao()
    private lateinit var room: String

    @Before fun setup() {
        MeetingDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        room = runBlocking { MeetingRepository.createRoom(context, "Fixture", MeetingParticipantDraft("host", "Host", "host"), emptyList()) }
    }

    @After fun close() = MeetingDatabase.closeForTests()

    private suspend fun append(type: String, text: String, local: Boolean?, attachments: ConversationAttachments = ConversationAttachments()) =
        MeetingRepository.appendMessage(context, room, type, if (type == MeetingAuthorType.USER) null else "host",
            type, text, onDeviceOnly = local, attachments = attachments)

    private suspend fun history(local: Boolean, rows: List<MeetingMessageEntity>? = null) =
        MeetingRepository.participantHistory(context, room, "host", rows ?: dao.messages(room), includeOnDeviceHistory = local)

    private fun snapshot(content: String) = AgentContextSnapshot(operationId = "fixture",
        messages = listOf(ConversationMessage(role = "assistant", content = content)))

    @Test fun privateMemberRetroactivelyHidesRoundImageAndEarlierCheckpoint() = runBlocking(Dispatchers.IO) {
        val normal = append(MeetingAuthorType.USER, "ordinary", false)
        val uri = "data:image/png;base64,cHJpdmF0ZQ=="
        val user = append(MeetingAuthorType.USER, "with image", false,
            ConversationAttachments(images = listOf(PendingImageDraft("image", uri, uri, "image/png"))))
        val host = append(MeetingAuthorType.HOST, "early reply", false)
        val prefix = dao.messages(room)
        assertTrue(history(true).any { it.contentJson.contains(uri.substringAfter(',')) })
        MeetingRepository.saveParticipantContext(context, room, "host", snapshot("private checkpoint"), host.sortIndex)
        assertEquals("private checkpoint", history(false).single().content)
        append(MeetingAuthorType.AGENT, "restricted result", true)
        assertEquals(listOf(normal), MeetingRepository.shareableMeetingMessages(context, room, prefix))
        val public = history(false, prefix).single()
        assertEquals("meeting-history-${normal.id}", public.messageId)
        assertTrue(public.contentJson.isEmpty())
        assertEquals(true, MeetingRepository.notebookOnDeviceOnly(context, room, host.content))
        assertTrue(history(true).any { it.content == "private checkpoint" })
        assertNotNull(dao.latestEvent(room, "message_attachments:${user.id}"))
        val next = append(MeetingAuthorType.USER, "new ordinary round", false)
        MeetingRepository.saveParticipantContext(context, room, "host", snapshot("partial public snapshot"),
            next.sortIndex, includeOnDeviceHistory = false)
        assertTrue(history(true).any { it.content == "private checkpoint" })
        assertEquals(listOf(normal, next), MeetingRepository.shareableMeetingMessages(context, room, dao.messages(room)))
    }

    @Test fun privateFailureWithoutReplySurvivesRetryAndReopen() = runBlocking(Dispatchers.IO) {
        val user = append(MeetingAuthorType.USER, "original task", false)
        repeat(2) { MeetingRepository.restrictMeetingTurn(context, room, user.id) }
        val ordinary = append(MeetingAuthorType.USER, "next task", false)
        val replay = MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", user.content,
            messageId = user.id, onDeviceOnly = false)
        assertEquals(user.sortIndex, replay.sortIndex)
        MeetingDatabase.closeForTests()
        assertEquals(listOf(ordinary), MeetingRepository.shareableMeetingMessages(context, room, dao.messages(room)))
        assertEquals(2, history(true).size)
        assertEquals(1, dao.messageOriginEvents(room).count { it.type == "notebook_origin:${user.id}" })
        assertTrue(runCatching { MeetingRepository.restrictMeetingTurn(context, "other-room", user.id) }.isFailure)
    }

    @Test fun legacyOrdinaryMessagesSurviveWhileUnattributedCheckpointIsRebuilt() = runBlocking(Dispatchers.IO) {
        val user = append(MeetingAuthorType.USER, "ordinary legacy task", false)
        val reply = append(MeetingAuthorType.HOST, "ordinary legacy reply", false)
        for (message in listOf(user, reply)) dao.deleteEventType(room, "notebook_origin:${message.id}")
        MeetingRepository.saveParticipantContext(context, room, "host", snapshot("opaque summary"), reply.sortIndex)
        assertEquals(listOf(user, reply).map { "meeting-history-${it.id}" }, history(false).map { it.messageId })
        assertEquals("opaque summary", history(true).single().content)
        val local = append(MeetingAuthorType.USER, "仅在本机处理这些材料", null)
        val privateReply = append(MeetingAuthorType.HOST, "private reply", null)
        val later = append(MeetingAuthorType.USER, "next legacy task", null)
        val mixed = append(MeetingAuthorType.HOST, "old host could see private history", false)
        for (message in listOf(local, privateReply, later, mixed)) dao.deleteEventType(room, "notebook_origin:${message.id}")
        assertEquals(listOf(user, reply, later), MeetingRepository.shareableMeetingMessages(context, room, dao.messages(room)))
    }

    @Test fun restrictedMessageInsideCheckpointRebuildsFromVisibleRoomRows() = runBlocking(Dispatchers.IO) {
        val user = append(MeetingAuthorType.USER, "public request", false)
        val snapshot = AgentContextSnapshot(operationId = "fixture", messages = listOf(
            ConversationMessage(role = "assistant", content = "private source", onDeviceOnly = true)))
        MeetingRepository.saveParticipantContext(context, room, "host", snapshot, user.sortIndex)
        assertEquals("meeting-history-${user.id}", history(false).single().messageId)
        assertEquals("private source", history(true).single().content)
    }
}
