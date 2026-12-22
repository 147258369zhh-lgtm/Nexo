package io.github.mangi.nexo.fork.meeting

import android.content.Context
import android.util.Log
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.application.model.CatalogLoadState
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

internal object MeetingRoomCreationBridge : MeetingRoomCreation(MeetingRepository) {
    val initialOptions = MeetingRoomCreationOptions(
        profiles = profileOptions(SubagentProfile.BUILTIN_PROFILES),
        models = emptyList(),
        catalogLoading = true,
    )

    fun optionsFlow(context: Context, retry: Boolean = false): Flow<MeetingRoomCreationOptions> =
        observeOptions(reportFailure = { failure ->
            // Keep the type and code locations, never the exception message or user data.
            Log.w("MeetingOptions", failure.javaClass.name + " at " + failure.stackTrace.take(8).joinToString())
        }) {
            if (retry) NexoModelCatalog.retryLoad()
            combine(
                NexoModelCatalog.snapshot,
                A2ADatabase.get(context).dao().observeAgents(),
                RuntimeConfigRepository.subagentSettingsFlow(),
                MeetingSettingsStore.get(context.applicationContext).settings,
                RuntimeConfigRepository.modelCandidateSettingsFlow(),
            ) { catalog, agents, settings, meetingSettings, candidates ->
                buildCreationOptions(
                    providers = catalog.providers,
                    remoteProfiles = remoteProfiles(agents),
                    settings = settings,
                    meetingDefaultHostProfileId = meetingSettings.defaultHostProfileId,
                    poolCandidates = candidates.candidates,
                ).copy(
                    catalogLoadFailed = catalog.loadState == CatalogLoadState.FAILED,
                    catalogLoading = catalog.loadState == CatalogLoadState.LOADING,
                )
            }
        }

    // Opening the local stores can fail before combine even returns a Flow.
    internal fun observeOptions(
        reportFailure: (Exception) -> Unit,
        source: () -> Flow<MeetingRoomCreationOptions>,
    ): Flow<MeetingRoomCreationOptions> = flow {
        emitAll(source())
    }.retryWhen { cause, attempt ->
        if (cause is CancellationException || cause !is Exception) throw cause
        reportFailure(cause)
        attempt == 0L
    }.catch { cause ->
        if (cause is CancellationException || cause !is Exception) throw cause
        emit(initialOptions.copy(catalogLoading = false, catalogLoadFailed = true))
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
