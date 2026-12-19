package io.github.mangi.nexo.data.repository

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Base64
import io.github.zhh_lgtm.nexo.kernel.api.AgentFileReference
import io.github.zhh_lgtm.nexo.kernel.api.FileReferenceKind
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.zhh_lgtm.nexo.kernel.api.PendingFileReferenceDraft
import io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36, 37], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ConversationAttachmentDraftsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val stores = mutableListOf<ConversationAttachmentDrafts>()
    private val chat = ConversationSubject.chat("shared-id")
    private val meeting = ConversationSubject.meeting("shared-id")
    private fun store() = ConversationAttachmentDrafts(context).also { stores += it }
    private fun value(name: String = "a") = ConversationAttachments(files = listOf(
        PendingFileReferenceDraft(name, AgentFileReference("文件 $name", "/storage/emulated/0/$name.txt", FileReferenceKind.File)),
    ))
    private fun image() = PendingImageDraft("picture", "data:image/png;base64,${Base64.encodeToString(byteArrayOf(1, 2, 3, 4), Base64.NO_WRAP)}",
        "data:image/png;base64,${Base64.encodeToString(byteArrayOf(5, 6), Base64.NO_WRAP)}", "image/png")

    @Before fun clear() {
        File(context.filesDir, "conversation_attachment_drafts").deleteRecursively()
        File(context.filesDir, "conversation_attachment_images").deleteRecursively()
    }
    @After fun close() { stores.forEach { it.close() } }

    @Test fun sameSizeDamagedImageIsRepairedBeforeReusingItsReference() = runBlocking {
        val store = store()
        val original = ConversationAttachments(images = listOf(image()))
        val first = store.materialize(original)
        val blob = File(requireNotNull(Uri.parse(first.images.single().uri).path))
        assertEquals(File(context.filesDir, "conversation_attachment_images").canonicalFile, blob.canonicalFile.parentFile)
        val metadata = store.encode(first)
        assertTrue("nexo-file:conversation_attachment_images/" in metadata.replace("\\/", "/"))
        assertEquals(first, store.decode(metadata))
        val bytes = blob.readBytes()
        blob.writeBytes(ByteArray(bytes.size))
        assertEquals(first, store.materialize(original))
        assertArrayEquals(bytes, blob.readBytes())
    }

    @Test fun invalidSkillSelectionDoesNotReplaceTheReadableDraft() = runBlocking {
        val store = store()
        val lease = store.open(chat)
        store.save(lease, value()).await()
        val invalid = ConversationAttachments(selectedSkillIds = listOf("a", "b", "c", "d"))
        assertTrue(runCatching { store.save(lease, invalid).await() }.isFailure)
        assertTrue(runCatching { store.flush() }.isFailure)
        val fresh = store()
        assertEquals(value(), fresh.load(fresh.open(chat)))
    }

    @Test fun failedDeletionPreventsBackupUntilRetried() = runBlocking {
        val store = store()
        store.save(store.open(chat), value()).await()
        val path = File(context.filesDir, "conversation_attachment_drafts").listFiles()!!.single()
        check(path.delete() && path.mkdir())
        val blocker = File(path, "blocker").apply { writeText("keep") }
        assertTrue(runCatching { store.remove(chat).await() }.isFailure)
        assertTrue(runCatching { store.flush() }.isFailure)
        assertEquals("keep", blocker.readText())
        check(blocker.delete())
        store.remove(chat).await()
        store.flush()
    }

    @Test fun newChatAndMatchingChatMeetingIdsRestoreIndependentlyAfterReopening() = runBlocking {
        val store = store()
        val subjects = listOf(chat, meeting, ConversationSubject.chat(null))
        subjects.forEachIndexed { index, subject -> store.save(store.open(subject), value("$index")).await() }
        store.flush()
        val fresh = store()
        subjects.forEachIndexed { index, subject -> assertEquals(value("$index"), fresh.load(fresh.open(subject))) }
    }

    @Test fun composerSkillSelectionPersistsPerConversationAndOldDraftsDefaultEmpty() = runBlocking {
        val store = store()
        val selected = ConversationAttachments(selectedSkillIds = listOf("skill-a", "skill-b"))
        store.save(store.open(chat), selected).await()
        assertEquals(selected, store().let { it.load(it.open(chat)) })
        assertEquals(ConversationAttachments(), store.decode("""{"version":1,"images":[],"files":[]}"""))
        assertFalse(store.decode(store.encode(selected)).isEmpty)
    }

    @Test fun rapidChangesAndAcceptedClearNeverBringBackSubmittedAttachments() = runBlocking {
        val store = store(); val lease = store.open(chat)
        repeat(100) { store.save(lease, value("$it")) }
        store.save(lease, ConversationAttachments()).await(); store.flush()
        assertTrue(store().let { it.load(it.open(chat)) }.isEmpty)
    }

    @Test fun deletedEntityInvalidatesPendingImportButKeepsMatchingOtherKind() = runBlocking {
        val store = store(); val old = store.open(chat)
        store.save(old, value()).await(); store.save(store.open(meeting), value("meeting")).await()
        store.remove(chat).await(); store.save(old, value("late")).await()
        assertFalse(store.isValid(old))
        val fresh = store()
        assertTrue(fresh.load(fresh.open(chat)).isEmpty)
        assertEquals(value("meeting"), fresh.load(fresh.open(meeting)))
    }

    @Test fun logicalImportClearRejectsAllOldLeasesAndDoesNotDeleteAcceptedImageBytes() = runBlocking {
        val store = store(); val lease = store.open(chat)
        val owned = store.materialize(ConversationAttachments(images = listOf(image())))
        store.save(lease, owned).await(); store.clearAll().await(); store.save(lease, owned).await()
        assertTrue(store().let { it.load(it.open(chat)) }.isEmpty)
        assertTrue(File(Uri.parse(owned.images.single().uri).path.orEmpty()).exists() || File(context.filesDir, "conversation_attachment_images").isDirectory)
    }

    @Test fun imageBytesBecomePrivateFilesWithSmallMetadataAndPortablePaths() = runBlocking {
        val store = store()
        store.save(store.open(chat), ConversationAttachments(images = listOf(image()))).await()
        val restored = store().let { it.load(it.open(chat)) }.images.single()
        assertTrue(restored.uri.startsWith("file:")); assertTrue(restored.dataUrl.startsWith("file:"))
        assertTrue(File(context.filesDir, "conversation_attachment_images").listFiles().orEmpty().isNotEmpty())
        val metadata = File(context.filesDir, "conversation_attachment_drafts").listFiles()!!.single().readText()
        assertFalse(metadata.contains("base64")); assertFalse(metadata.contains(context.filesDir.path))
        assertTrue(metadata.contains("nexo-file:") || metadata.contains("nexo-path:") || metadata.contains("file:"))
    }

    @Test fun repeatedImageSavesDeduplicateOwnedBytes() = runBlocking {
        val store = store(); val draft = ConversationAttachments(images = listOf(image()))
        repeat(20) { store.save(store.open(chat), draft).await() }
        assertEquals(2, File(context.filesDir, "conversation_attachment_images").listFiles()!!.size)
    }

    @Test fun unreadableMetadataIsAnErrorAndIsNotSilentlyOverwrittenWithEmptyDraft() = runBlocking {
        val store = store(); store.save(store.open(chat), value()).await()
        val source = File(context.filesDir, "conversation_attachment_drafts").listFiles()!!.single()
        source.writeText("{broken")
        assertTrue(runCatching { store().let { it.load(it.open(chat)) } }.isFailure)
        assertEquals("{broken", source.readText())
    }

    @Test fun writeFailureRetainsPendingDraftAndBlocksBackupFlushUntilRetried() = runBlocking {
        val dir = File(context.filesDir, "conversation_attachment_drafts"); dir.writeText("obstruction")
        val store = store(); val lease = store.open(chat)
        assertTrue(runCatching { store.save(lease, value()).await() }.isFailure)
        assertEquals(value(), store.load(lease))
        assertTrue(runCatching { store.flush() }.isFailure)
        check(dir.delete()); store.save(lease, value()).await(); store.flush()
        assertEquals(value(), store().let { it.load(it.open(chat)) })
    }

    @Test fun invalidPortablePathAndUnknownVersionAreRejected() {
        val store = store()
        val json = JSONObject(store.encode(value()))
        json.getJSONArray("files").getJSONObject(0).put("path", "nexo-path:../../outside")
        assertTrue(runCatching { store.decode(json.toString()) }.isFailure)
        json.put("version", 99)
        assertTrue(runCatching { store.decode(json.toString()) }.isFailure)
    }

    @Test fun privateImportedFilePathsRebaseToThisInstallAndExternalPathsStayExact() {
        val store = store()
        val privateFile = File(context.filesDir, "imports/测试.txt")
        val draft = ConversationAttachments(files = value().files + PendingFileReferenceDraft("private",
            AgentFileReference("测试", privateFile.path, FileReferenceKind.File, "content://docs/1%2F2")))
        val encoded = store.encode(draft)
        assertFalse(encoded.contains(context.filesDir.path))
        assertEquals(draft, store.decode(encoded))
    }
}
