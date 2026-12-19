package io.github.mangi.nexo.agent.voice

import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.SpeechConnectionSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.SpeechCredentialField
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.provider.SharedProviderCredentials

open class SpeechCredentialResolver(
    private val availableProviders: suspend () -> List<ProviderSetting>,
) {
    fun supportsProviderAccount(settings: SpeechSettings, synthesis: Boolean): Boolean = field(settings, synthesis) != null

    fun accounts(settings: SpeechSettings, synthesis: Boolean, providers: List<ProviderSetting>): List<ProviderSetting> =
        providers.filter { key(settings, synthesis, listOf(it)) != null }

    fun hasDedicatedKey(settings: SpeechSettings, stored: SpeechCredentials, synthesis: Boolean): Boolean = when (field(settings, synthesis)) {
        SpeechCredentialField.GEMINI_TTS -> stored.geminiTts.isNotBlank()
        SpeechCredentialField.DEEPSEEK_TTS -> stored.deepSeekTts.isNotBlank()
        SpeechCredentialField.DEEPSEEK_ASR -> stored.deepSeekAsr.isNotBlank()
        SpeechCredentialField.QWEN_TTS -> stored.qwenTts.isNotBlank()
        SpeechCredentialField.QWEN_ASR -> stored.qwenAsr.isNotBlank()
        SpeechCredentialField.XIAOMI_TTS -> stored.xiaomiTts.isNotBlank()
        SpeechCredentialField.XIAOMI_ASR -> stored.xiaomiAsr.isNotBlank()
        else -> false
    }

    suspend fun resolve(
        settings: SpeechSettings,
        stored: SpeechCredentials,
        synthesis: Boolean,
        cloud: suspend () -> Pair<CloudToolsSettings, CloudToolsCredentials>? = { null },
        providers: suspend () -> List<ProviderSetting> = availableProviders,
    ): SpeechCredentials {
        val source = if (synthesis) settings.ttsConnectionSource else settings.asrConnectionSource
        if (source == SpeechConnectionSource.RECOGNITION) {
            val fields = recognitionReuse(settings).takeIf { synthesis } ?: invalidSharedConnection()
            val recognition = resolve(settings, stored, false, cloud, providers)
            return applyShared(stored, fields.map { (target, origin) -> target to recognition.value(origin) })
        }
        if (source == SpeechConnectionSource.CLOUD) {
            val connection = cloudConnection(settings, synthesis) ?: invalidSharedConnection()
            val (config, secrets) = cloud() ?: invalidSharedConnection()
            val fields = connection.speech
            val pair = when (connection) {
                io.github.mangi.nexo.data.repository.ServiceConnection.BAIDU_ASR,
                io.github.mangi.nexo.data.repository.ServiceConnection.BAIDU_TTS -> {
                    if (!isOfficial(config.baidu.baseUrl, "aip.baidubce.com")) invalidSharedConnection()
                    listOf(secrets.baiduApiKey, secrets.baiduSecretKey)
                }
                else -> {
                    if (!isOfficial(config.tencent.baseUrl, "tms.tencentcloudapi.com")) invalidSharedConnection()
                    listOf(secrets.tencentSecretId, secrets.tencentSecretKey)
                }
            }
            return applyShared(stored, fields.zip(pair))
        }
        val field = field(settings, synthesis) ?: return stored
        val boundId = if (synthesis) settings.ttsAccountId else settings.asrAccountId
        if (boundId == null && hasDedicatedKey(settings, stored, synthesis)) return stored
        val choices = providers().let { rows -> if (boundId == null) rows else rows.filter { it.id == boundId } }
        val key = key(settings, synthesis, choices)
        if (key != null) return stored.withValue(field, key)
        if (boundId != null) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "语音绑定的模型提供商账户不可用，请重新选择")
        return stored
    }

    private fun invalidSharedConnection(): Nothing = throw SpeechFailure(SpeechErrorCode.CONFIGURATION,
        "共享语音账户不可用，或服务范围已变更；请重新选择凭据来源")

    private fun applyShared(stored: SpeechCredentials, fields: List<Pair<SpeechCredentialField, String>>): SpeechCredentials {
        if (fields.any { (_, key) -> key.isBlank() || key.length > 8192 || key.any(Char::isISOControl) }) invalidSharedConnection()
        return fields.fold(stored) { credentials, (field, key) -> credentials.withValue(field, key) }
    }

    private fun canonicalHttps(raw: String): String? = raw.trim().toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null &&
            raw.none { ch -> ch.isISOControl() || ch == '\\' || ch == '%' || ch == '@' }
    }?.toString()?.trimEnd('/')

    private fun isOfficial(raw: String, host: String) = canonicalHttps(raw) == "https://$host"

    fun canReuseRecognition(settings: SpeechSettings): Boolean = recognitionReuse(settings) != null

    private fun recognitionReuse(settings: SpeechSettings): List<Pair<SpeechCredentialField, SpeechCredentialField>>? {
        val (tts, asr) = settings.tts to settings.asr
        fun sameEndpoint(a: String, b: String) = canonicalHttps(a)?.let { it == canonicalHttps(b) } == true
        val pairs = when {
            tts == TtsProvider.QWEN && asr in setOf(AsrProvider.QWEN_REALTIME, AsrProvider.QWEN_FLASH, AsrProvider.QWEN_FILE) &&
                sameEndpoint(settings.qwenTts.endpoint(), settings.qwenAsr.endpoint()) ->
                listOf(SpeechCredentialField.QWEN_TTS to SpeechCredentialField.QWEN_ASR)
            tts == TtsProvider.DEEPSEEK && asr == AsrProvider.DEEPSEEK &&
                sameEndpoint(settings.deepSeekTts.baseUrl, settings.deepSeekAsr.baseUrl) ->
                listOf(SpeechCredentialField.DEEPSEEK_TTS to SpeechCredentialField.DEEPSEEK_ASR)
            tts == TtsProvider.XIAOMI && asr == AsrProvider.XIAOMI ->
                listOf(SpeechCredentialField.XIAOMI_TTS to SpeechCredentialField.XIAOMI_ASR)
            tts == TtsProvider.AZURE && asr == AsrProvider.AZURE &&
                settings.azureTts.region.equals(settings.azureAsr.region, ignoreCase = true) ->
                listOf(SpeechCredentialField.AZURE_TTS to SpeechCredentialField.AZURE_ASR)
            tts == TtsProvider.BAIDU && asr == AsrProvider.BAIDU -> listOf(
                SpeechCredentialField.BAIDU_TTS_API_KEY to SpeechCredentialField.BAIDU_ASR_API_KEY,
                SpeechCredentialField.BAIDU_TTS_SECRET_KEY to SpeechCredentialField.BAIDU_ASR_SECRET_KEY)
            tts == TtsProvider.TENCENT && asr == AsrProvider.TENCENT && settings.tencentTts.region == settings.tencentAsr.region -> listOf(
                SpeechCredentialField.TENCENT_TTS_SECRET_ID to SpeechCredentialField.TENCENT_ASR_SECRET_ID,
                SpeechCredentialField.TENCENT_TTS_SECRET_KEY to SpeechCredentialField.TENCENT_ASR_SECRET_KEY)
            tts == TtsProvider.IFLYTEK && asr == AsrProvider.IFLYTEK && settings.iflytekTts.appId.isNotBlank() &&
                settings.iflytekTts.appId == settings.iflytekAsr.appId -> listOf(
                SpeechCredentialField.IFLYTEK_TTS_API_KEY to SpeechCredentialField.IFLYTEK_ASR_API_KEY,
                SpeechCredentialField.IFLYTEK_TTS_API_SECRET to SpeechCredentialField.IFLYTEK_ASR_API_SECRET)
            tts == TtsProvider.DOUBAO && asr == AsrProvider.DOUBAO &&
                sameEndpoint(settings.doubaoTts.baseUrl, settings.doubaoAsr.baseUrl) &&
                settings.doubaoTts.legacyAuth == settings.doubaoAsr.legacyAuth &&
                (!settings.doubaoTts.legacyAuth || settings.doubaoTts.appId.isNotBlank() &&
                    settings.doubaoTts.appId == settings.doubaoAsr.appId) ->
                listOf(SpeechCredentialField.DOUBAO_TTS to SpeechCredentialField.DOUBAO_ASR)
            else -> null
        }
        return pairs
    }

    fun cloudConnection(settings: SpeechSettings, synthesis: Boolean): io.github.mangi.nexo.data.repository.ServiceConnection? {
        val name = if (synthesis) settings.tts.name else settings.asr.name
        return if (name in setOf("BAIDU", "TENCENT"))
            io.github.mangi.nexo.data.repository.ServiceConnection.valueOf(name + if (synthesis) "_TTS" else "_ASR") else null
    }

    private fun key(settings: SpeechSettings, synthesis: Boolean, providers: List<ProviderSetting>): String? = when (field(settings, synthesis)) {
        SpeechCredentialField.GEMINI_TTS -> SharedProviderCredentials.geminiSpeech(settings.geminiTts.baseUrl, providers)
        SpeechCredentialField.DEEPSEEK_TTS -> SharedProviderCredentials.deepSeek(settings.deepSeekTts.baseUrl, providers)
        SpeechCredentialField.DEEPSEEK_ASR -> SharedProviderCredentials.deepSeek(settings.deepSeekAsr.baseUrl, providers)
        SpeechCredentialField.QWEN_TTS -> SharedProviderCredentials.bailianSpeech(settings.qwenTts.endpoint(), providers)
        SpeechCredentialField.QWEN_ASR -> SharedProviderCredentials.bailianSpeech(settings.qwenAsr.endpoint(), providers)
        SpeechCredentialField.XIAOMI_TTS, SpeechCredentialField.XIAOMI_ASR -> SharedProviderCredentials.mimoSpeech(providers)
        else -> null
    }

    private fun field(settings: SpeechSettings, synthesis: Boolean): SpeechCredentialField? = if (synthesis) when (settings.tts) {
        TtsProvider.GEMINI -> SpeechCredentialField.GEMINI_TTS
        TtsProvider.DEEPSEEK -> SpeechCredentialField.DEEPSEEK_TTS
        TtsProvider.QWEN -> SpeechCredentialField.QWEN_TTS
        TtsProvider.XIAOMI -> SpeechCredentialField.XIAOMI_TTS
        else -> null
    } else when (settings.asr) {
        AsrProvider.DEEPSEEK -> SpeechCredentialField.DEEPSEEK_ASR
        AsrProvider.QWEN_REALTIME, AsrProvider.QWEN_FLASH, AsrProvider.QWEN_FILE -> SpeechCredentialField.QWEN_ASR
        AsrProvider.XIAOMI -> SpeechCredentialField.XIAOMI_ASR
        else -> null
    }
}
