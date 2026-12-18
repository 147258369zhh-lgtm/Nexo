package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling
import io.github.mangi.nexo.agent.model.runtime.LocalEngineStopCoordinator
import io.github.mangi.nexo.agent.model.runtime.LocalTextModelSelectionCoordinator
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.*
import kotlinx.coroutines.Dispatchers
import java.util.UUID
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.github.mangi.nexo.agent.voice.LocalSpeechKind

/** Existing UI and startup entry points share the native owners and the same generation slot. */
internal class LocalModelApplicationService(
    private val registerTextAction: suspend (String) -> Any? = { LocalModelRepository.activateBuiltInRuntime(it) },
    private val selectBuiltInRuntimeAction: suspend (String, Long) -> Any? = { id, revision ->
        LocalModelRepository.selectBuiltInRuntime(id, revision)
    },
    private val readSelectionRevision: suspend () -> Long = {
        SettingsDataStore.settingsWithModelSelectionRevision().second
    },
    private val loadTextAction: (suspend (LocalModelRecord, Boolean, suspend () -> Unit) -> LocalModelRuntimeSnapshot)? = null,
    private val readSpeechSettingsWithRevision: suspend () -> Pair<SpeechSettings, Long> = {
        SettingsDataStore.speechSettingsWithRevision()
    },
    private val warmUpSpeechAction: suspend (SpeechSettings, LocalSpeechKind) -> Unit = { settings, kind ->
        LocalSpeechRuntime.warmUp(settings, kind)
    },
    private val saveSpeechAfterWarmup: suspend (SpeechSettings, Long) -> Any? = { settings, revision ->
        SpeechSettingsRepository.saveAfterWarmup(settings, revision)
    },
) {
    private val localEngineStopCoordinator = LocalEngineStopCoordinator(
        activeHostPid = { kind, recordId -> NexoLocalEngines.activeHostPid(kind, recordId) },
        stopEngine = { kind, recordId ->
            LocalInferenceScheduling.stopModel(recordId).use {
                withContext(Dispatchers.IO) {
                    withTimeout(5_000) {
                        NexoLocalEngines.arbiter.stop(kind, recordId)
                    }
                }
            }
        },
        reapHost = { pid -> LocalHostProcessReaper.reap(pid) },
    )
    private val textSelectionCoordinator = LocalTextModelSelectionCoordinator(
        registerText = registerTextAction,
        loadText = { record, automatic, beforeLoad ->
            val loader = loadTextAction ?: ::loadText
            loader(record, automatic, beforeLoad)
        },
        readSelectionRevision = readSelectionRevision,
        selectBuiltInRuntime = selectBuiltInRuntimeAction,
    )

    val speechStates get() = LocalSpeechRuntime.states
    val embeddingState get() = LocalEmbeddingRuntime.state

    suspend fun startEmbedding(record: LocalModelRecord) {
        val context = SettingsDataStore.applicationContext()
        NexoLocalEngines.bindContext(context)
        LocalEmbeddingRuntime.warmUp(context, record)
    }

    suspend fun embed(
        recordId: String,
        text: String,
        requestId: String = UUID.randomUUID().toString(),
    ): LocalEmbeddingResult {
        val record = LocalModelRepository.record(recordId) ?: throw IllegalArgumentException("本地向量模型记录不存在")
        return LocalEmbeddingRuntime.embed(SettingsDataStore.applicationContext(), record, text, requestId)
    }

    suspend fun stopEmbedding(recordId: String) {
        stopIsolatedEngine(LocalEngineKind.EMBEDDING, recordId)
    }

    /** Make the model available without loading it or changing the default selection. */
    suspend fun registerText(recordId: String) = registerTextAction(recordId)

    suspend fun refreshCatalog(context: Context) {
        withContext(Dispatchers.IO) { LocalModelRepository.init(context.applicationContext) }
        LocalModelRepository.refresh()
    }

    suspend fun benchmark(record: LocalModelRecord) {
        val result = LocalModelPerformanceMonitor.benchmark(record)
        LocalModelRepository.recordBenchmark(record.id, result)
    }

    /**
     * Starts a built-in local text model and registers it in the model picker WITHOUT overwriting
     * the user's current primary model (`SELECTED_PROVIDER_ID` / `SELECTED_MODEL_ID`).
     */
    suspend fun startText(record: LocalModelRecord, automatic: Boolean = false): LocalModelRuntimeSnapshot {
        return textSelectionCoordinator.start(record, automatic)
    }

    /** Explicitly promotes a built-in local text model to the global primary chat model. */
    suspend fun setAsPrimary(record: LocalModelRecord) {
        textSelectionCoordinator.setAsPrimary(record)
    }

    private suspend fun loadText(
        record: LocalModelRecord,
        automatic: Boolean,
        beforeLoad: suspend () -> Unit,
    ): LocalModelRuntimeSnapshot {
        val kind = NexoLocalEngines.textEngineKindFor(record.format)
            ?: throw IllegalArgumentException("LOCAL_TEXT_FORMAT_UNSUPPORTED")
        return LocalInferenceScheduling.warmUp(record.id, automatic = false) {
            beforeLoad()
            NexoLocalEngines.arbiter.acquireText(kind, record.id, NativeLaunchKind.USER)
            LocalModelRuntimeStateHost.runtime.value
        }
    }

    suspend fun startSpeech(record: LocalModelRecord, automatic: Boolean = false) {
        val kind = requireNotNull(localSpeechKind(record)) { "LOCAL_SPEECH_FORMAT_UNSUPPORTED" }
        val (before, revision) = readSpeechSettingsWithRevision()
        val next = when (kind) {
            LocalSpeechKind.TTS -> before.copy(tts = TtsProvider.LOCAL, localTtsModelId = record.id,
                localTtsVoiceId = before.localTtsVoiceId.takeIf { before.localTtsModelId == record.id }.orEmpty(),
                localTtsLocale = before.localTtsLocale.takeIf { before.localTtsModelId == record.id }.orEmpty())
            LocalSpeechKind.ASR -> before.copy(asr = AsrProvider.LOCAL, localAsrModelId = record.id)
        }
        warmUpSpeechAction(next, kind)
        // Automatic warmup after download/import must never overwrite configured cloud ASR/TTS.
        if (!automatic) {
            saveSpeechAfterWarmup(next, revision)
        }
    }

    suspend fun stop(record: LocalModelRecord) {
        if ("embedding" in record.outputModalities) {
            stopIsolatedEngine(LocalEngineKind.EMBEDDING, record.id)
            return
        }
        if (localSpeechKind(record) != null) return LocalSpeechRuntime.stop(record.id)
        val kind = NexoLocalEngines.textEngineKindFor(record.format) ?: return
        stopIsolatedEngine(kind, record.id)
    }

    private suspend fun stopIsolatedEngine(kind: LocalEngineKind, recordId: String) {
        localEngineStopCoordinator.stop(kind, recordId)
    }

    suspend fun delete(context: Context, record: LocalModelRecord) {
        if ("embedding" in record.outputModalities) stop(record)
        suspend fun removeRecord() {
            val speech = SpeechSettingsRepository.settings()
            if (speech.localTtsModelId == record.id || speech.localAsrModelId == record.id) {
                val removingAsr = speech.localAsrModelId == record.id
                SpeechSettingsRepository.save(speech.copy(
                    tts = if (speech.localTtsModelId == record.id) TtsProvider.NONE else speech.tts,
                    recognitionEnabled = if (removingAsr) false else speech.recognitionEnabled,
                    localTtsModelId = if (speech.localTtsModelId == record.id) "" else speech.localTtsModelId,
                    localAsrModelId = if (removingAsr) "" else speech.localAsrModelId))
            }
            LocalModelRepository.delete(context, record.id)
        }
        if ("embedding" in record.outputModalities) LocalInferenceScheduling.stopModel(record.id).use {
            LocalEmbeddingRuntime.stop(record.id)
            removeRecord()
        }
        else if (localSpeechKind(record) != null) LocalSpeechRuntime.whileStopped(record.id) { removeRecord() }
        else LocalInferenceScheduling.stopModel(record.id).use { stop(record); removeRecord() }
    }
}
