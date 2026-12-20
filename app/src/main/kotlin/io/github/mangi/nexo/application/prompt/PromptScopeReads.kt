package io.github.mangi.nexo.application.prompt

import android.content.Context
import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.fork.meeting.MeetingDatabase
import io.github.mangi.nexo.fork.meeting.MeetingParticipantEntity
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Application-layer read boundary for prompt scope pickers, keeping Room DAOs out of UI. */
internal object PromptScopeReads {
    suspend fun loadSnapshot(context: Context): PromptScopeSnapshot = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val loadedConfig = runCatching { PromptInjectionStore.load() }
            .getOrDefault(PromptInjectionConfig())
        val loadedProviders = runCatching { ProviderRepository.allProviders() }
            .getOrDefault(emptyList())
        val loadedConversations = runCatching {
            NexoDatabase.get(appContext).conversationDao().conversationIdentities()
                .sortedByDescending { it.updatedAt }
                .take(500)
                .map { PromptConversationOption(id = it.id, title = it.title, updatedAt = it.updatedAt) }
        }.getOrDefault(emptyList())
        val loadedSubagents = runCatching {
            SubagentProfileCatalog.listAll().map { profile ->
                PromptSubagentOption(name = profile.name, summary = profile.summary)
            }
        }.getOrDefault(emptyList())
        val loadedMeetings = runCatching {
            val dao = MeetingDatabase.get(appContext).meetingDao()
            dao.roomsFlow().first()
                .filter { it.archivedAt == null }
                .map { room -> meetingOption(room, dao.participants(room.id)) }
        }.getOrDefault(emptyList())
        val loadedCharacters = runCatching {
            NexoDatabase.get(appContext).characterDao().characterRows()
                .filterNot { it.archived }
                .sortedByDescending { it.updatedAt }
                .map { character -> PromptCharacterOption(character.id, character.name) }
        }.getOrDefault(emptyList())
        val loadedAutomations = runCatching {
            AgentTaskDatabase.get(appContext).agentTaskDao().definitionsNow()
                .map { definition -> PromptAutomationOption(definition.id, definition.title) }
        }.getOrDefault(emptyList())
        PromptScopeSnapshot(
            config = loadedConfig,
            providers = loadedProviders,
            conversations = loadedConversations,
            subagents = loadedSubagents,
            meetings = loadedMeetings,
            characters = loadedCharacters,
            automations = loadedAutomations,
            projects = emptyList(),
        )
    }

    private fun meetingOption(
        room: MeetingRoomEntity,
        participants: List<MeetingParticipantEntity>,
    ): PromptMeetingOption = PromptMeetingOption(
        id = room.id,
        title = room.title,
        participants = participants.map { participant ->
            PromptParticipantOption(
                profileName = participant.profileName,
                displayName = participant.displayName,
                enabled = participant.enabled,
            )
        },
    )
}
