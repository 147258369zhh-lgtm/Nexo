package io.github.mangi.nexo.application.conversation

import android.content.Context
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ConversationDraft
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.DraftPreset
import io.github.mangi.nexo.storage.DatabaseRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [36], qualifiers = "en-rUS")
class AgentDraftRecoveryTest {
    private lateinit var context: Context
    private lateinit var drafts: ConversationDraftRepository
    private lateinit var attachments: ConversationAttachmentDrafts

    @Before fun setup() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        drafts = ConversationDraftRepository.get(context)
        attachments = ConversationAttachmentDrafts.get(context)
        drafts.clearAll().await()
        attachments.clearAll().await()
    }

    @Test fun emptyDatabaseStaysEmpty() = runBlocking {
        assertTrue(AgentConversationStore.loadForUi(context).conversationsById.isEmpty())
    }

    @Test fun pendingTextRecoversAndUntrackedDraftDoesNot() = runBlocking {
        val id = "draft-pending"
        val deleted = "draft-deleted"
        drafts.trackPending(id)
        drafts.save(drafts.open(ConversationSubject.chat(id)), ConversationDraft("hello")).await()
        drafts.save(drafts.open(ConversationSubject.chat(deleted)), ConversationDraft("old")).await()
        val snapshot = AgentConversationStore.loadForUi(context)
        assertTrue(id in snapshot.conversationsById)
        assertFalse(deleted in snapshot.conversationsById)
        assertTrue(drafts.pendingIds().isEmpty())
    }

    @Test fun pendingAttachmentsWithoutTextRecoverOnlyTheirOwnConversation() = runBlocking {
        val id = "draft-attachments"
        val subject = ConversationSubject.chat(id)
        val files = ConversationAttachments(selectedSkillIds = listOf("skill"))
        drafts.trackPending(id)
        attachments.save(attachments.open(subject), files).await()
        assertEquals(setOf(id), AgentConversationStore.loadForUi(context).conversationsById.keys)
        assertNull(drafts.readPersisted(subject))
        assertEquals(files, attachments.load(attachments.open(subject)))
        assertTrue(drafts.pendingIds().isEmpty())
        assertEquals(setOf(id), AgentConversationStore.loadForUi(context).conversationsById.keys)
    }

    @Test fun emptyOrDiscardedPendingDraftsDoNotCreateConversations() = runBlocking {
        drafts.trackPending("draft-empty")
        val discarded = "draft-discarded"
        drafts.trackPending(discarded)
        val lease = attachments.open(ConversationSubject.chat(discarded))
        attachments.save(lease, ConversationAttachments(selectedSkillIds = listOf("skill"))).await()
        drafts.untrackPending(discarded).await()
        assertEquals(setOf("draft-empty"), drafts.pendingIds())
        assertTrue(AgentConversationStore.loadForUi(context).conversationsById.isEmpty())
        assertTrue(drafts.pendingIds().isEmpty())
    }

    @Test fun legacyDraftAndSkillsMigrateOnce() = runBlocking {
        val legacy = ConversationSubject.chat(null)
        val text = ConversationDraft("legacy", preset = DraftPreset("p", "Preset", 1))
        val files = ConversationAttachments(selectedSkillIds = listOf("skill"))
        drafts.save(drafts.open(legacy), text).await()
        attachments.save(attachments.open(legacy), files).await()
        val first = AgentConversationStore.loadForUi(context)
        val id = first.conversationsById.keys.single()
        assertTrue(id.startsWith("draft-"))
        assertEquals(text, drafts.readPersisted(ConversationSubject.chat(id)))
        assertEquals(files, attachments.load(attachments.open(ConversationSubject.chat(id))))
        assertNull(drafts.readPersisted(legacy))
        assertTrue(attachments.load(attachments.open(legacy)).isEmpty)
        assertEquals(setOf(id), AgentConversationStore.loadForUi(context).conversationsById.keys)
        assertTrue(NexoDatabase.get(context).conversationDao().conversationExists(id))
    }
}
