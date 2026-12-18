package io.github.mangi.nexo.fork.conversations

fun ConversationFolderEntity.toModel() = ConversationFolder(
    id = id,
    name = name,
    sortOrder = sortOrder,
    createdAt = createdAt,
    updatedAt = updatedAt,
    parentId = parentId,
)

fun ConversationExtensionEntity.toModel() = ConversationExtension(
    conversationId = conversationId,
    kind = kind,
    folderId = folderId,
    folderSortOrder = folderSortOrder,
    lastActiveAt = lastActiveAt,
    lastMessageAt = lastMessageAt,
    archivedAt = archivedAt,
    archiveReason = archiveReason,
    autoArchiveExempt = autoArchiveExempt,
    contextWindowOverride = contextWindowOverride,
    compactionModelId = compactionModelId,
    compactionProviderId = compactionProviderId,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

fun ConversationArchiveSettingsEntity.toModel() = ConversationArchiveSettings(
    enabled = enabled,
    idleDays = idleDays.coerceIn(MIN_ARCHIVE_IDLE_DAYS, MAX_ARCHIVE_IDLE_DAYS),
    exemptPinned = exemptPinned,
    exemptMeetings = exemptMeetings,
    exemptRunning = exemptRunning,
    lastCheckedAt = lastCheckedAt,
    lastError = lastError,
)

fun ConversationArchiveSettings.toEntity() = ConversationArchiveSettingsEntity(
    enabled = enabled,
    idleDays = idleDays.coerceIn(MIN_ARCHIVE_IDLE_DAYS, MAX_ARCHIVE_IDLE_DAYS),
    exemptPinned = exemptPinned,
    exemptMeetings = exemptMeetings,
    exemptRunning = exemptRunning,
    lastCheckedAt = lastCheckedAt,
    lastError = lastError,
)

const val MIN_ARCHIVE_IDLE_DAYS = 1
const val MAX_ARCHIVE_IDLE_DAYS = 3650
