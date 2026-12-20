package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling
import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.LocalModelPerformanceMonitor
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository

/** Existing UI and startup entry points share the native owners and the same generation slot. */
internal class LocalModelApplicationService(
    registerTextAction: suspend (String) -> Any? = { LocalModelRepository.activateBuiltInRuntime(it) },
    selectBuiltInRuntimeAction: suspend (String, Long) -> Any? = { id, revision ->
        LocalModelRepository.selectBuiltInRuntime(id, revision)
    },
    readSelectionRevision: suspend () -> Long = {
        SettingsDataStore.settingsWithModelSelectionRevision().second
    },
    loadTextAction: (suspend (LocalModelRecord, Boolean, suspend () -> Unit) -> LocalModelRuntimeSnapshot)? = null,
    readSpeechSettingsWithRevision: suspend () -> Pair<SpeechSettings, Long> = {
        SettingsDataStore.speechSettingsWithRevision()
    },
    warmUpSpeechAction: suspend (SpeechSettings, LocalSpeechKind) -> Unit = { settings, kind ->
        LocalSpeechRuntime.warmUp(settings, kind)
    },
    saveSpeechAfterWarmup: suspend (SpeechSettings, Long) -> Any? = { settings, revision ->
        SpeechSettingsRepository.saveAfterWarmup(settings, revision)
    },
) : LocalModelOperations(
    registerTextAction = registerTextAction,
    selectBuiltInRuntime = selectBuiltInRuntimeAction,
    readSelectionRevision = readSelectionRevision,
    loadText = loadTextAction,
    applicationContext = { SettingsDataStore.applicationContext() },
    store = { LocalModelRepository },
    measure = { LocalModelPerformanceMonitor.benchmark(it) },
    bindContext = { NexoLocalEngines.bindContext(it) },
    embeddings = { LocalEmbeddingRuntime },
    warmUp = { id, load -> LocalInferenceScheduling.warmUp(id, automatic = false, block = load) },
    arbiter = { NexoLocalEngines.arbiter },
    snapshot = { LocalModelRuntimeStateHost.runtime.value },
    lifecycle = LocalModelLifecycle(
        isSpeech = { localSpeechKind(it) != null },
        stopSpeech = { LocalSpeechRuntime.stop(it) },
        withSpeechStopped = { id, action -> LocalSpeechRuntime.whileStopped(id, action) },
        blockInference = { LocalInferenceScheduling.stopModel(it) },
        stopEngine = { kind, id -> LocalModelResourceOwner.stop(kind, id) },
        detachSpeech = { id ->
            val settings = SpeechSettingsRepository.settings()
            settings.withoutLocalSpeechModel(id)?.let { SpeechSettingsRepository.save(it) }
        },
    ),
) {
    private val speech = LocalSpeechSelection(readSpeechSettingsWithRevision, warmUpSpeechAction, saveSpeechAfterWarmup)
    val speechStates get() = LocalSpeechRuntime.states

    suspend fun startSpeech(record: LocalModelRecord, automatic: Boolean = false) = speech.start(record, automatic)
}
