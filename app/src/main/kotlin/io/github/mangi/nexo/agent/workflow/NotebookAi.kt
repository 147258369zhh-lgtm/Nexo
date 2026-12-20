package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.voice.pcmToWav
import android.content.Context
import io.github.mangi.nexo.agent.voice.SpeechRecognitionProfile
import io.github.mangi.nexo.agent.voice.SpeechTranscriptRefiner
import io.github.mangi.nexo.agent.voice.finishSpeechTranscript
import io.github.mangi.nexo.agent.voice.loadSpeechRecognitionProfile
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.agent.voice.*
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.supportsLiveRecognition
import io.github.mangi.nexo.data.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal suspend fun transcribeComposerSpeech(context: Context, pcm: ByteArray): String = withContext(Dispatchers.IO) {
    require(pcm.isNotEmpty() && pcm.size % 2 == 0 && pcm.size <= SpeechRecorder.MAX_BYTES) { "没有可转写的录音" }
    val profile = loadSpeechRecognitionProfile(context, SpeechSettingsRepository.settings())
    val raw = withTimeout(95_000) { transcribeNotebookPcm(context, pcm, null, profile) }
    finishSpeechTranscript(raw, profile.settings.refineTranscript) { SpeechTranscriptRefiner(context).refine(it) }
}

private suspend fun transcribeNotebookPcm(context: Context, pcm: ByteArray, wav: ByteArray?,
    profile: SpeechRecognitionProfile,
): String {
    val settings = profile.settings
    val secrets = profile.credentials
    val result = when {
        settings.asr == AsrProvider.LOCAL -> LocalSpeechRuntime.transcribe(settings, pcm)
        settings.asr.supportsLiveRecognition() -> coroutineScope {
            val frames = Channel<ByteArray>(2)
            val producer = launch {
                try { for (frame in notepadPcmFrames(pcm)) {
                    frames.send(frame); delay(frame.size * 1000L / (SpeechRecorder.RATE * 2))
                } } finally { frames.close() }
            }
            try { recognizeSpeechStream(settings, secrets, frames, {}, {}, {}, 0) }
            finally { producer.cancel(); frames.cancel() }
        }
        else -> recognizeSpeechFile(context, settings, secrets, wav ?: pcmToWav(pcm)) {}
    }
    require(result.isNotBlank()) { "没有识别到语音" }
    return result
}


/** Uses the existing runtime owner, model choice, budget and cancellation policy. No tools or fallback. */
internal class NotebookAi(private val context: Context, private val notes: NotebookRepository) {
    suspend fun transcribe(name: String): String = withContext(Dispatchers.IO) {
        val settings = SpeechSettingsRepository.settings()
        if (notes.hasRestrictedAttachment(name)) {
            require(settings.asr == AsrProvider.LOCAL) { "该录音只能使用本机转写" }
        }
        // Pin the checked provider for all chunks, even if settings change during a long recording.
        val profile = loadSpeechRecognitionProfile(context, settings, requireEnabled = false)
        transcribeNotebookWav(notes.attachment(name)) { pcm, wav ->
            transcribeNotebookPcm(context, pcm, wav, profile)
        }
    }

    private fun coordinator(controller: AgentRunController) = NotebookAiCoordinator(
        notes = notes,
        runText = { instruction, input, ownerId ->
            val config = RuntimeConfigRepository.entryTextRuntimeConfig(EntryTextModelRole.NOTEBOOK)
                ?: error("请先在模型策略中配置可用的文本模型")
            RuntimeModelTasks.run(
                context = context,
                kind = RuntimeModelTaskKind.NOTEPAD,
                config = config,
                instruction = instruction,
                input = input,
                ownerId = ownerId,
                controller = controller,
            )
        },
    )

    suspend fun generateHome(action: NotebookHomeAiAction, ids: Set<String>, question: String,
        controller: AgentRunController): NotebookAiResult =
        coordinator(controller).generateHome(action, ids, question, controller::throwIfCancelled)

    suspend fun extractStructured(
        ids: Set<String>,
        extraHint: String,
        controller: AgentRunController,
    ): NotebookStructuredExtraction =
        coordinator(controller).extractStructured(ids, extraHint, controller::throwIfCancelled)

    suspend fun planAutomatic(source: String, folders: List<String>, controller: AgentRunController): NotebookAutoPlan =
        coordinator(controller).planAutomatic(source, folders, controller::throwIfCancelled)
}
