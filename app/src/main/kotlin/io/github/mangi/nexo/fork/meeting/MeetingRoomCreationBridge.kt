package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

internal object MeetingRoomCreationBridge : MeetingRoomCreation(MeetingRepository) {
    fun optionsFlow(context: Context): Flow<MeetingRoomCreationOptions> = combine(
        NexoModelCatalog.snapshot.onStart { NexoModelCatalog.ensureLoadedSnapshot() }
            .filter { it.loadState == CatalogLoadState.LOADED },
        A2ADatabase.get(context).dao().observeAgents(),
        RuntimeConfigRepository.subagentSettingsFlow(),
        MeetingSettingsStore.get(context.applicationContext).settings,
    ) { catalogSnapshot, agents, settings, meetingSettings ->
        val poolCandidates = io.github.mangi.nexo.data.datastore.SettingsDataStore
            .modelCandidateSettings()
            .candidates
        buildCreationOptions(
            providers = catalogSnapshot.providers,
            remoteProfiles = remoteProfiles(agents),
            settings = settings,
            meetingDefaultHostProfileId = meetingSettings.defaultHostProfileId,
            poolCandidates = poolCandidates,
        )
    }.flowOn(Dispatchers.IO)

    override suspend fun loadOptions(context: Context): MeetingRoomCreationOptions = withContext(Dispatchers.IO) {
        val snapshot = NexoModelCatalog.ensureLoadedSnapshot()
        val remoteAgents = A2ADatabase.get(context).dao().observeAgents().first()
        val settings = RuntimeConfigRepository.subagentSettings()
        val meetingSettings = MeetingSettingsStore.get(context.applicationContext).current
        val poolCandidates = io.github.mangi.nexo.data.datastore.SettingsDataStore
            .modelCandidateSettings()
            .candidates
        buildCreationOptions(
            providers = snapshot.providers,
            remoteProfiles = remoteProfiles(remoteAgents),
            settings = settings,
            meetingDefaultHostProfileId = meetingSettings.defaultHostProfileId,
            poolCandidates = poolCandidates,
        )
    }

    private fun remoteProfiles(agents: List<A2AAgentEntity>): List<MeetingProfileOption> =
        agents.filter { it.enabled }.map { agent ->
            MeetingProfileOption(
                name = "${agent.displayName} · A2A",
                summary = agent.endpointUrl,
                builtIn = false,
                remoteAgentId = agent.id,
            )
        }
}
