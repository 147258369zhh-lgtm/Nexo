package io.github.mangi.nexo.application.conversation

import io.github.mangi.nexo.data.repository.ConversationAttachments

internal fun QueuedMessageUi.toStoredMessage() = QueuedConversationMessage(
    id, content, ConversationAttachments(pendingImages, pendingFileReferences, selectedSkillIds),
    immediateInterrupt, sourcePluginIds, sourcePluginRequestIds,
)

internal fun QueuedConversationMessage.toQueuedMessageUi() = QueuedMessageUi(
    id, content, attachments.images, attachments.files, immediateInterrupt, attachments.selectedSkillIds,
    sourcePluginIds, sourcePluginRequestIds,
)
