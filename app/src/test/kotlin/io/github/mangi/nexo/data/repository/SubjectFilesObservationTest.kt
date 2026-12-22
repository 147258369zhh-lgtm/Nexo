package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.meeting.MeetingAuthorType
import io.github.mangi.nexo.fork.meeting.MeetingDatabase
import io.github.mangi.nexo.fork.meeting.MeetingParticipantDraft
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.storage.withTransaction
import io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class SubjectFilesObservationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        NexoDatabase.closeForTests()
        MeetingDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        File(context.filesDir, "workspace-artifacts.json").delete()
    }

    @After fun tearDown() {
        NexoDatabase.closeForTests()
        MeetingDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        File(context.filesDir, "workspace-artifacts.json").delete()
    }

    @Test fun conversationFilesObserveAttachmentsAddedAfterOpening() = runBlocking(Dispatchers.IO) {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(ConversationEntity("chat", "Chat", false, createdAt = 1, updatedAt = 1)))
        val initial = CompletableDeferred<Unit>()
        val added = async {
            withTimeout(10_000) { SubjectFilesRepository.observeFiles(context, "conversation", "chat")
                .onEach { if (it.isEmpty()) initial.complete(Unit) }.first { it.isNotEmpty() } }
        }
        withTimeout(10_000) { initial.await() }
        val uri = Uri.parse("content://subject-files.test/conversation-image")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        dao.insertMessages(listOf(ConversationMessageEntity("message", "chat", 0, "user",
            "inspect", imagesJson = JSONArray().put(uri.toString()).toString())))
        val files = added.await()
        assertEquals(listOf("输入图片 1"), files.map { it.artifact.label })
        assertTrue(files.single().input)
        assertTrue(SubjectFilesRepository.files(context, "conversation", "other").isEmpty())
    }

    @Test fun replacingMessageWithoutChangingCountStillRefreshesAttachments() = runBlocking(Dispatchers.IO) {
        val db = NexoDatabase.get(context)
        val dao = db.conversationDao()
        dao.insertConversations(listOf(ConversationEntity("chat", "Chat", false, createdAt = 1, updatedAt = 1)))
        val message = ConversationMessageEntity("message", "chat", 0, "user", "inspect")
        dao.insertMessages(listOf(message))
        val initial = CompletableDeferred<Unit>()
        val added = async {
            withTimeout(10_000) { SubjectFilesRepository.observeFiles(context, "conversation", "chat")
                .onEach { if (it.isEmpty()) initial.complete(Unit) }.first { it.isNotEmpty() } }
        }
        withTimeout(10_000) { initial.await() }
        val uri = Uri.parse("content://subject-files.test/replacement")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(byteArrayOf(4, 5, 6)))
        db.withTransaction {
            dao.deleteConversationMessages("chat")
            dao.insertMessages(listOf(message.copy(imagesJson = JSONArray().put(uri.toString()).toString())))
        }
        assertEquals("输入图片 1", added.await().single().artifact.label)
    }

    @Test fun meetingFilesObserveAttachmentsAddedAfterOpening() = runBlocking(Dispatchers.IO) {
        val room = MeetingRepository.createRoom(context, "Room", MeetingParticipantDraft("lead", "Lead", "host"), emptyList())
        val initial = CompletableDeferred<Unit>()
        val added = async {
            withTimeout(10_000) { SubjectFilesRepository.observeFiles(context, "meeting", room)
                .onEach { if (it.isEmpty()) initial.complete(Unit) }.first { it.isNotEmpty() } }
        }
        withTimeout(10_000) { initial.await() }
        val uri = Uri.parse("content://subject-files.test/meeting-image")
        shadowOf(context.contentResolver).registerInputStream(uri, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", "inspect",
            attachments = ConversationAttachments(images = listOf(PendingImageDraft("image", uri.toString(), "", "image/png"))))
        val files = added.await()
        assertEquals(listOf("输入图片 1"), files.map { it.artifact.label })
        assertTrue(files.single().input)
        assertTrue(SubjectFilesRepository.files(context, "meeting", "other").isEmpty())
    }

    @Test fun openConversationObservesNewOutputWithoutExposingOtherSubjects() = runBlocking(Dispatchers.IO) {
        val initial = CompletableDeferred<Unit>()
        val added = async {
            withTimeout(10_000) {
                SubjectFilesRepository.observeFiles(context, "conversation", "chat")
                    .onEach { if (it.isEmpty()) initial.complete(Unit) }
                    .first { it.any { file -> file.artifact.id == "own-output" } }
            }
        }
        withTimeout(10_000) { initial.await() }
        val store = WorkspaceArtifactStore(context)
        store.record("run", "other.txt", id = "other-output", subjectType = "conversation", subjectId = "other")
        store.record("run", "own.txt", id = "own-output", subjectType = "conversation", subjectId = "chat")
        assertEquals(listOf("own-output"), added.await().map { it.artifact.id })
        assertEquals(listOf("other-output"), SubjectFilesRepository.files(context, "conversation", "other").map { it.artifact.id })
    }

    @Test fun runCompletionRechecksAtomicReplacementWhilePanelIsOpen() = runBlocking(Dispatchers.IO) {
        val store = WorkspaceArtifactStore(context)
        store.record("run", "old.txt", id = "old", subjectType = "conversation", subjectId = "chat")
        val completions = MutableStateFlow(0)
        val initial = CompletableDeferred<Unit>()
        val updated = async {
            withTimeout(10_000) {
                SubjectFilesRepository.observeFiles(context, "conversation", "chat", completions.map { Unit })
                    .onEach { if (it.singleOrNull()?.artifact?.id == "old") initial.complete(Unit) }
                    .first { it.singleOrNull()?.artifact?.id == "new" }
            }
        }
        withTimeout(10_000) { initial.await() }
        val index = File(context.filesDir, "workspace-artifacts.json").toPath()
        val replacement = index.resolveSibling("external-index-completed")
        Files.writeString(replacement, """[{"id":"new","runId":"run","path":"new.txt","subjectType":"conversation","subjectId":"chat"}]""")
        Files.move(replacement, index, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        completions.value++
        assertEquals("new.txt", updated.await().single().artifact.path)
    }

    @Test fun reopeningConversationReadsExternallyReplacedIndex() = runBlocking(Dispatchers.IO) {
        val store = WorkspaceArtifactStore(context)
        store.record("run", "old.txt", id = "old", subjectType = "conversation", subjectId = "chat")
        assertEquals(listOf("old"), SubjectFilesRepository.observeFiles(context, "conversation", "chat").first().map { it.artifact.id })
        val index = File(context.filesDir, "workspace-artifacts.json").toPath()
        val replacement = index.resolveSibling("external-index-test")
        Files.writeString(replacement, """[{"id":"new","runId":"run","path":"new.txt","subjectType":"conversation","subjectId":"chat"}]""")
        Files.move(replacement, index, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        assertEquals(listOf("new"), SubjectFilesRepository.observeFiles(context, "conversation", "chat").first().map { it.artifact.id })
    }

    @Test fun unreadableImageDoesNotHideOtherMeetingAttachments() = runBlocking(Dispatchers.IO) {
        val room = MeetingRepository.createRoom(context, "Room", MeetingParticipantDraft("lead", "Lead", "host"), emptyList())
        val missing = Uri.parse("content://subject-files.test/revoked")
        shadowOf(context.contentResolver).registerInputStream(missing, object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("Attachment is no longer readable")
        })
        val valid = Uri.parse("content://subject-files.test/valid")
        shadowOf(context.contentResolver).registerInputStream(valid, ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", "inspect",
            attachments = ConversationAttachments(images = listOf(
                PendingImageDraft("missing", missing.toString(), "", "image/png"),
                PendingImageDraft("valid", valid.toString(), "", "image/png"),
            )))

        assertEquals(listOf("输入图片 2"), SubjectFilesRepository.files(context, "meeting", room).map { it.artifact.label })
    }

    @Test fun deviceLedgerRejectsRelativeAndTraversingPaths() {
        val store = WorkspaceArtifactStore(context)
        for (path in listOf("relative.image", "C:relative.image", "/parent/../escape.image")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                store.record(runId = "subject-import", path = path, label = "image", kind = "input",
                    status = WorkspaceArtifact.STATUS_VERIFIED, id = "invalid", subjectType = "conversation",
                    subjectId = "chat", location = "device", mediaType = "image/png", sizeBytes = 3L)
            }
        }
        assertTrue(store.forSubject("conversation", "chat").isEmpty())
    }

    @Test fun simultaneousScansOfAnInlineImagePublishOneIntactFile() = runBlocking(Dispatchers.IO) {
        val dao = NexoDatabase.get(context).conversationDao()
        dao.insertConversations(listOf(ConversationEntity("chat", "Chat", false, createdAt = 1, updatedAt = 1)))
        val images = JSONArray().put("data:image/png;BASE64,AQID").toString()
        dao.insertMessages(listOf(ConversationMessageEntity("message", "chat", 0, "user", "inspect", imagesJson = images)))
        val scans = List(6) { async { SubjectFilesRepository.files(context, "conversation", "chat") } }
        val entries = scans.map { it.await().single() }
        assertEquals(1, entries.map { it.artifact.id }.distinct().size)
        assertTrue(File(entries.first().artifact.path).readBytes().contentEquals(byteArrayOf(1, 2, 3)))
    }
}
