package io.github.mangi.nexo.application.capability

import io.github.mangi.nexo.agent.voice.SpeechCredentialResolver
import io.github.mangi.nexo.agent.voice.validateSpeechSettings
import io.github.mangi.nexo.application.capability.ConfiguredCapabilities.SpeechChoice
import io.github.mangi.nexo.application.capability.ConfiguredCapabilities.selectSpeech
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.repository.ServiceConnection
import kotlinx.coroutines.CancellationException

class SpeechChoices(private val resolver: SpeechCredentialResolver) {
    suspend fun available(settings: SpeechSettings, stored: SpeechCredentials?, providers: List<ProviderSetting>,
        cloud: Pair<CloudToolsSettings, CloudToolsCredentials>?, synthesis: Boolean, localInstalled: Boolean,
        includeSetup: Boolean = false): List<SpeechChoice> {
        val id = if (synthesis) settings.ttsAccountId else settings.asrAccountId
        val source = if (synthesis) settings.ttsConnectionSource else settings.asrConnectionSource
        val selected = SpeechChoice(asr = settings.asr.takeUnless { synthesis }, tts = settings.tts.takeIf { synthesis },
            accountId = id, accountName = providers.firstOrNull { it.id == id }?.name, source = source)
        val result = mutableListOf(selected.copy(current = true, ready = selected.tts == TtsProvider.NONE ||
            stored != null && speechReady(settings, stored, synthesis, cloud, providers)))
        fun add(choice: SpeechChoice) {
            if (choice.asr != selected.asr || choice.tts != selected.tts || choice.accountId != selected.accountId ||
                choice.source != selected.source) result += choice
        }
        val candidates = if (synthesis) TtsProvider.entries.map { SpeechChoice(tts = it) }
            else AsrProvider.entries.map { SpeechChoice(asr = it) }
        for (choice in candidates) {
            val target = selectSpeech(settings, choice)
            val local = choice.tts == TtsProvider.LOCAL || choice.asr == AsrProvider.LOCAL
            if (local || choice.tts == TtsProvider.NONE) {
                if (!local || localInstalled) add(choice)
                continue
            }
            if (stored == null) continue
            for (account in resolver.accounts(target, synthesis, providers)) {
                val explicit = choice.copy(accountId = account.id, accountName = account.name)
                val ready = speechReady(selectSpeech(settings, explicit), stored, synthesis, cloud, providers)
                if (ready || includeSetup) add(explicit.copy(ready = ready))
            }
            val dedicatedReady = speechReady(target, stored, synthesis, cloud, emptyList())
            if (dedicatedReady || includeSetup && hasIndependentSpeechCredential(choice, stored))
                add(choice.copy(ready = dedicatedReady))
            val sharedCloud = choice.copy(source = SpeechConnectionSource.CLOUD, accountName = "共享云连接")
            if (resolver.cloudConnection(target, synthesis) != null &&
                speechReady(selectSpeech(settings, sharedCloud), stored, synthesis, cloud, providers)) add(sharedCloud)
            if (synthesis && resolver.canReuseRecognition(target)) {
                val sharedAsr = choice.copy(source = SpeechConnectionSource.RECOGNITION, accountName = "与识别共用")
                if (speechReady(selectSpeech(settings, sharedAsr), stored, true, cloud, providers)) add(sharedAsr)
            }
        }
        return result
    }

    private fun hasIndependentSpeechCredential(choice: SpeechChoice, credentials: SpeechCredentials): Boolean {
        val engine = (choice.tts?.name ?: choice.asr?.name ?: return false).let {
            when {
                it.startsWith("QWEN_") -> "QWEN"
                it == "XIAOMI" -> "MIMO"
                else -> it
            }
        }
        val kind = if (choice.tts != null) "TTS" else "ASR"
        val connection = ServiceConnection.entries.firstOrNull { it.name == "${engine}_$kind" } ?: return false
        return connection.speech.isNotEmpty() && connection.speech.all { credentials.value(it).isNotBlank() }
    }

    private suspend fun speechReady(settings: SpeechSettings, credentials: SpeechCredentials, synthesis: Boolean,
        cloud: Pair<CloudToolsSettings, CloudToolsCredentials>?, providers: List<ProviderSetting>): Boolean = try {
        val resolved = resolver.resolve(settings, credentials, synthesis, cloud = { cloud }, providers = { providers })
        validateSpeechSettings(settings.copy(recognitionEnabled = true), resolved, synthesis)
        true
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { false }
}
