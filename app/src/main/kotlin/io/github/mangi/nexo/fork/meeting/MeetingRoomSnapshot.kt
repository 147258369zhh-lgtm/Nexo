package io.github.mangi.nexo.fork.meeting

internal data class MeetingRoomSnapshot(
    val room: MeetingRoomEntity,
    val participants: List<MeetingParticipantEntity>,
    val messages: List<MeetingMessageEntity>,
    val tasks: List<MeetingTaskEntity>,
    val timelineEvents: List<MeetingEventEntity> = emptyList(),
    val messageAttachments: Map<String, io.github.mangi.nexo.data.repository.ConversationAttachments> = emptyMap(),
)
