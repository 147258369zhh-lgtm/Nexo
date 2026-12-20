package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord

class LocalSpeechSelection(
    private val readSpeechSettingsWithRevision: suspend () -> Pair<SpeechSettings, Long>,
    private val warmUpSpeechAction: suspend (SpeechSettings, LocalSpeechKind) -> Unit,
    private val saveSpeechAfterWarmup: suspend (SpeechSettings, Long) -> Any?,
) {
    suspend fun start(record: LocalModelRecord, automatic: Boolean = false) {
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
}

/** A null result means no speech preference refers to the model being removed. */
fun SpeechSettings.withoutLocalSpeechModel(recordId: String): SpeechSettings? {
    val removingAsr = localAsrModelId == recordId
    val removingTts = localTtsModelId == recordId
    if (!removingAsr && !removingTts) return null
    return copy(
        tts = if (removingTts) TtsProvider.NONE else tts,
        recognitionEnabled = if (removingAsr) false else recognitionEnabled,
        localTtsModelId = if (removingTts) "" else localTtsModelId,
        localAsrModelId = if (removingAsr) "" else localAsrModelId,
    )
}
