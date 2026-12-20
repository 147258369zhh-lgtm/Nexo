package io.github.mangi.nexo.ui.app

import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationAttachmentDrafts
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns draft IO and its main-thread load bookkeeping, not chat state or message submission. */
internal class ChatAttachmentDraftCoordinator(
    context: Context,
    private val scope: CoroutineScope,
    private val onFailure: (Int) -> Unit,
) {
    private val drafts = ConversationAttachmentDrafts.get(context)
    private val loaded = mutableSetOf<ConversationSubject>()
    private val loadMutex = Mutex()

    fun resetLoaded() = loaded.clear()
    fun isLoaded(subject: ConversationSubject) = subject in loaded
    fun markLoaded(subject: ConversationSubject) { loaded += subject }
    fun forgetLoaded(subject: ConversationSubject) { loaded -= subject }

    suspend fun delete(subject: ConversationSubject) = withContext(Dispatchers.Main.immediate) {
        drafts.remove(subject)
        forgetLoaded(subject)
    }

    suspend fun restore(
        subject: ConversationSubject,
        readCurrent: () -> AgentChatHomeUiState?,
        apply: (AgentChatHomeUiState) -> Unit,
    ) = withContext(Dispatchers.Main.immediate) {
        loadMutex.withLock {
            if (isLoaded(subject)) return@withLock
            try {
                val lease = drafts.open(subject)
                val stored = drafts.load(lease)
                if (!drafts.isValid(lease)) return@withLock
                val current = readCurrent()
                if (current != null && current.messageEdit == null) {
                    // Preserve attachments accepted while the load was in flight.
                    val images = (stored.images + current.pendingImages).distinctBy { it.id }
                    val files = (stored.files + current.pendingFileReferences).distinctBy { it.reference.absolutePath }
                    val skills = current.selectedSkillIds.ifEmpty { stored.selectedSkillIds }
                    val value = ConversationAttachments(images, files, skills)
                    // The load already owns these bytes. Only write if a live change needs merging.
                    if (value != stored) save(lease, value)
                    apply(current.copy(pendingImages = images, pendingFileReferences = files, selectedSkillIds = skills))
                    markLoaded(subject)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                onFailure(R.string.attachment_draft_load_failed)
            }
        }
    }

    fun clear(subject: ConversationSubject) = save(drafts.open(subject), ConversationAttachments())

    fun saveChanges(subject: ConversationSubject, before: AgentChatHomeUiState, after: AgentChatHomeUiState) {
        // Streaming only changes messages. Compare effective pre-edit attachment lists by identity first.
        if ((before.messageEdit?.previousImages ?: before.pendingImages) === (after.messageEdit?.previousImages ?: after.pendingImages) &&
            (before.messageEdit?.previousFileReferences ?: before.pendingFileReferences) ===
                (after.messageEdit?.previousFileReferences ?: after.pendingFileReferences) &&
            before.selectedSkillIds === after.selectedSkillIds) return
        val value = snapshot(after)
        if (snapshot(before) != value) save(drafts.open(subject), value)
    }

    private fun snapshot(state: AgentChatHomeUiState) = ConversationAttachments(
        state.messageEdit?.previousImages ?: state.pendingImages,
        state.messageEdit?.previousFileReferences ?: state.pendingFileReferences,
        state.selectedSkillIds,
    )

    private fun save(lease: ConversationAttachmentDrafts.Lease, value: ConversationAttachments) {
        drafts.save(lease, value).invokeOnCompletion { failure ->
            if (failure != null) scope.launch(Dispatchers.Main) { onFailure(R.string.attachment_draft_save_failed) }
        }
    }
}
