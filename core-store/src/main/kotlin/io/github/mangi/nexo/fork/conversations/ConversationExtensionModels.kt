package io.github.mangi.nexo.fork.conversations

const val MEETING_CONVERSATION_KIND = "meeting"

const val MANUAL_ARCHIVE_REASON = "manual"
const val IDLE_ARCHIVE_REASON = "idle"

data class ConversationFolder(
    val id: String,
    val name: String,
    val sortOrder: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val parentId: String? = null,
)

data class ConversationExtension(
    val conversationId: String,
    val kind: String = CHAT_CONVERSATION_KIND,
    val folderId: String? = null,
    val folderSortOrder: Long = 0L,
    val lastActiveAt: Long,
    val lastMessageAt: Long = 0L,
    val archivedAt: Long? = null,
    val archiveReason: String? = null,
    val autoArchiveExempt: Boolean = false,
    val contextWindowOverride: Int? = null,
    val compactionModelId: String? = null,
    val compactionProviderId: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

data class ConversationArchiveSettings(
    val enabled: Boolean = true,
    val idleDays: Int = 30,
    val exemptPinned: Boolean = true,
    val exemptMeetings: Boolean = true,
    val exemptRunning: Boolean = true,
    val lastCheckedAt: Long? = null,
    val lastError: String? = null,
)

data class ConversationExtensionSnapshot(
    val folders: List<ConversationFolder> = emptyList(),
    val conversations: Map<String, ConversationExtension> = emptyMap(),
    val archiveSettings: ConversationArchiveSettings = ConversationArchiveSettings(),
)

data class ConversationArchiveCandidate(
    val conversationId: String,
    val isPinned: Boolean,
    val isMeeting: Boolean,
    val isRunning: Boolean,
) {
    fun isEligible(settings: ConversationArchiveSettings): Boolean =
        !isMeeting || !settings.exemptMeetings
}

object ConversationFolderOrdering {
    fun sortFolders(folders: List<ConversationFolder>): List<ConversationFolder> =
        folders.sortedWith(compareBy<ConversationFolder> { it.sortOrder }.thenBy { it.name.lowercase() })

    fun sortInFolder(
        conversations: List<ConversationExtension>,
        folderId: String,
    ): List<ConversationExtension> = conversations
        .filter { it.folderId == folderId }
        .sortedWith(
            compareBy<ConversationExtension> { it.folderSortOrder }
                .thenByDescending { it.lastActiveAt },
        )
}
