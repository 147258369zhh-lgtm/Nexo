package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.kernel.api.PendingFileReferenceDraft
import io.github.zhh_lgtm.nexo.kernel.api.PendingImageDraft

data class ConversationAttachments(
    val images: List<PendingImageDraft> = emptyList(),
    val files: List<PendingFileReferenceDraft> = emptyList(),
    val selectedSkillIds: List<String> = emptyList(),
) {
    val isEmpty get() = images.isEmpty() && files.isEmpty() && selectedSkillIds.isEmpty()
}
