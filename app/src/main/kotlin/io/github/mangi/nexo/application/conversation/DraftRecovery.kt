package io.github.mangi.nexo.application.conversation

import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationDraftRepository

internal object DraftRecovery {
    suspend fun recover(context: Context) {
        val drafts = ConversationDraftRepository.get(context)
        val attachments = ConversationAttachmentDrafts.get(context)
        val database = NexoDatabase.get(context)
        val legacy = ConversationSubject.chat(null)
        val text = drafts.load(drafts.open(legacy))
        val files = attachments.load(attachments.open(legacy))
        if (text != null || !files.isEmpty) {
            val id = drafts.legacyMigrationId()
            val target = ConversationSubject.chat(id)
            val targetText = drafts.load(drafts.open(target))
            val targetFiles = attachments.load(attachments.open(target))
            if (text != null) {
                check(targetText == null || targetText == text) { "Legacy draft target has different text" }
                if (targetText == null) drafts.save(drafts.open(target), text).await()
                check(drafts.readPersisted(target) == text) { "Legacy draft text verification failed" }
            }
            if (!files.isEmpty) {
                check(targetFiles.isEmpty || targetFiles == files) { "Legacy draft target has different attachments" }
                if (targetFiles.isEmpty) attachments.save(attachments.open(target), files).await()
                check(attachments.load(attachments.open(target)) == files) { "Legacy draft attachment verification failed" }
            }
            ensureConversation(database, id)
            if (text != null) drafts.remove(legacy).await()
            if (!files.isEmpty) attachments.remove(legacy).await()
            drafts.finishLegacyMigration()
        } else if (drafts.existingLegacyMigrationId() != null) {
            drafts.finishLegacyMigration()
        }
        for (id in drafts.pendingIds()) {
            val subject = ConversationSubject.chat(id)
            if (!database.conversationDao().conversationExists(id) &&
                (drafts.load(drafts.open(subject)) != null || !attachments.load(attachments.open(subject)).isEmpty)
            ) {
                ensureConversation(database, id)
            }
            drafts.untrackPending(id).await()
        }
    }

    private suspend fun ensureConversation(database: NexoDatabase, id: String) {
        database.withTransaction {
            val dao = database.conversationDao()
            if (!dao.conversationExists(id)) {
                val now = System.currentTimeMillis()
                dao.insertConversations(listOf(ConversationEntity(
                    id = id, title = "", thinkingEnabled = false, createdAt = now, updatedAt = now,
                )))
            }
        }
    }
}
