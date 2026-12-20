package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.device.AgentFileReferenceGateway
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.fork.meeting.MeetingRepository

internal object SubjectFilesRepository : SubjectFileStore(
    importDocument = { context, uri ->
        when (val result = AgentFileReferenceGateway.importDocumentUri(context, uri)) {
            is AgentFileReferenceGateway.Resolution.Success -> result.reference
            is AgentFileReferenceGateway.Resolution.Failure -> null
        }
    },
    conversationDao = { NexoDatabase.get(it).conversationDao() },
    meetingAttachments = MeetingRepository::attachmentChanges,
)
