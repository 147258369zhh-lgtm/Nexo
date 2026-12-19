package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.meeting.MeetingRepository

internal object SubjectFilesRepository : SubjectFileStore(
    conversationDao = { NexoDatabase.get(it).conversationDao() },
    meetingAttachments = MeetingRepository::attachmentChanges,
)
