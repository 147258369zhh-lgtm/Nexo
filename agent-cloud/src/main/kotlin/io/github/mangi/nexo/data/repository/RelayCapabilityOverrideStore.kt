package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isDedicatedOpenAiImageModel
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class RelayMultimodalCapability(val label: String) {
    IMAGE_GEN("生图"),
    IMAGE_EDIT("改图"),
    VIDEO_GEN("生视频"),
    MUSIC_GEN("生音乐"),
    TTS("语音合成 TTS"),
    ASR("语音识别 ASR"),
    OCR("文档 OCR"),
    EMBEDDING("向量 Embedding"),
    RERANK("重排 Rerank"),
    WEB_SEARCH("联网搜索"),
}

@Serializable
data class RelayProviderCapabilities(
    val providerId: String,
    val enabledCapabilities: Set<RelayMultimodalCapability> = emptySet(),
    val capabilityModels: Map<RelayMultimodalCapability, String> = emptyMap(),
    val autoDetectedAt: Long? = null,
)

data class RelayDetectionResult(
    val capabilities: RelayProviderCapabilities,
    val inspectedModelCount: Int,
    val usedRemoteFetch: Boolean,
)

/**
 * SharedPreferences-backed persistence and deterministic auto-detector for custom relay / aggregator
 * (`中转站`) multimodal capabilities. Zero Room migrations and zero `agent.*` imports.
 */
object RelayCapabilityOverrideStore {
    private const val PREFS_NAME = "nexo_relay_capability_overrides"
    private const val KEY_PREFIX = "relay_caps_"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _changes = MutableStateFlow(0L)
    val changes: StateFlow<Long> = _changes.asStateFlow()

    private val imageGenRegex = Regex(
        "dall-e|gpt-image|flux|imagen|ideogram|midjourney|recraft|qwen-image|kolors|cogview|sdxl|seedream|stable-diffusion|hidream|wan2\\.\\d+-t2i|wanx.*image|grok-imagine-image|(?:^|[-_/:.])mj(?:$|[-_/:.v0-9])",
        RegexOption.IGNORE_CASE,
    )
    private val imageEditRegex = Regex(
        "gpt-image|image-edit|kontext|inpaint|wan2\\.\\d+-image|qwen-image-edit|seededit|flux.*edit|dall-e-2",
        RegexOption.IGNORE_CASE,
    )
    private val videoGenRegex = Regex(
        "sora|kling|veo|runway|luma|minimax-video|hailuo|seedance|wanx.*video|wan2\\.\\d+-(?:t2v|i2v|ti2v)|vidu|cogvideo|pika|gen-3|gen-4",
        RegexOption.IGNORE_CASE,
    )
    private val musicGenRegex = Regex(
        "suno|udio|minimax-music|music_v\\d|(?:^|[-_/:.])music(?:$|[-_/:.0-9])|chirp-v",
        RegexOption.IGNORE_CASE,
    )
    private val ttsRegex = Regex(
        "(?:^|[-_/:.])tts(?:$|[-_/:.0-9])|cosyvoice|fish-speech|eleven|openai-tts|speech-\\d|sambert|kokoro|chattts|minimax-tts",
        RegexOption.IGNORE_CASE,
    )
    private val asrRegex = Regex(
        "whisper|paraformer|sensevoice|funasr|transcrib|(?:^|[-_/:.])asr(?:$|[-_/:.0-9])",
        RegexOption.IGNORE_CASE,
    )
    private val ocrRegex = Regex(
        "(?:^|[-_/:.])ocr(?:$|[-_/:.0-9])|deepseek-ocr|mistral-ocr|dots-ocr|got-ocr|paddleocr|mineru",
        RegexOption.IGNORE_CASE,
    )
    private val embeddingRegex = Regex(
        "embedding|text-embedding|bge-(?!rerank)|jina-embeddings|e5-large|gte-(?!rerank)|voyage-|embed-v",
        RegexOption.IGNORE_CASE,
    )
    private val rerankRegex = Regex(
        "rerank|bge-reranker|gte-rerank|jina-reranker|cohere-rerank",
        RegexOption.IGNORE_CASE,
    )
    private val webSearchRegex = Regex(
        "perplexity|sonar|tavily|bocha|web[-_]?search|-search(?:-|$)|search-preview|(?:^|[-_/:.])search(?:$|[-_/:.])",
        RegexOption.IGNORE_CASE,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private class Host(
        val app: Context,
        val fetch: suspend (ProviderSetting) -> Result<List<Model>>,
    )

    @Volatile private var host: Host? = null

    fun initialize(context: Context, fetch: suspend (ProviderSetting) -> Result<List<Model>>) {
        host = Host(context.applicationContext, fetch)
    }

    fun isRelayCandidate(provider: ProviderSetting): Boolean {
        if (provider.usesEmbeddedMagpie || provider.usesMagpieGateway) return false
        if (provider.id.startsWith("package-ai-")) return false
        val resolved = ProviderSourceRegistry.resolve(provider)
        return when (provider) {
            is CustomProviderSetting -> true
            is OpenAiCompatibleProviderSetting ->
                resolved == ProviderSourceTypes.CUSTOM || resolved == ProviderSourceTypes.OPENROUTER
            else -> false
        }
    }

    fun loadAll(context: Context): Map<String, RelayProviderCapabilities> {
        val result = linkedMapOf<String, RelayProviderCapabilities>()
        prefs(context).all.forEach { (key, rawValue) ->
            if (!key.startsWith(KEY_PREFIX)) return@forEach
            val raw = rawValue as? String ?: return@forEach
            val entry = runCatching { json.decodeFromString<RelayProviderCapabilities>(raw) }.getOrNull()
                ?: return@forEach
            val providerId = key.removePrefix(KEY_PREFIX)
            if (providerId.isNotBlank() && (entry.providerId.isBlank() || entry.providerId == providerId)) {
                result[providerId] = sanitize(entry.copy(providerId = providerId))
            }
        }
        return result
    }

    fun loadAll(): Map<String, RelayProviderCapabilities> =
        host?.app?.let(::loadAll).orEmpty()

    fun get(context: Context, providerId: String): RelayProviderCapabilities? {
        if (providerId.isBlank()) return null
        val raw = prefs(context).getString(KEY_PREFIX + providerId, null) ?: return null
        return runCatching { json.decodeFromString<RelayProviderCapabilities>(raw) }
            .getOrNull()
            ?.takeIf { it.providerId.isBlank() || it.providerId == providerId }
            ?.let { sanitize(it.copy(providerId = providerId)) }
    }

    fun get(providerId: String): RelayProviderCapabilities? =
        host?.app?.let { get(it, providerId) }

    fun save(context: Context, entry: RelayProviderCapabilities): RelayProviderCapabilities {
        val sanitized = sanitize(entry)
        require(sanitized.providerId.isNotBlank()) { "providerId must not be blank" }
        prefs(context).edit()
            .putString(KEY_PREFIX + sanitized.providerId, json.encodeToString(sanitized))
            .apply()
        _changes.update { it + 1L }
        return sanitized
    }

    fun save(entry: RelayProviderCapabilities): RelayProviderCapabilities {
        val context = host?.app ?: return sanitize(entry)
        return save(context, entry)
    }

    fun clear(context: Context, providerId: String) {
        if (providerId.isBlank()) return
        prefs(context).edit().remove(KEY_PREFIX + providerId).apply()
        _changes.update { it + 1L }
    }

    fun clear(providerId: String) {
        host?.app?.let { clear(it, providerId) }
    }

    fun matchesCapability(model: Model, capability: RelayMultimodalCapability): Boolean {
        val id = model.modelId.trim()
        val name = model.displayName.trim()
        if (id.isEmpty() && name.isEmpty()) return false
        val combined = if (name.isNotEmpty() && !name.equals(id, ignoreCase = true)) "$id $name" else id
        return when (capability) {
            RelayMultimodalCapability.IMAGE_GEN ->
                model.outputModalities.any { it.equals(Model.IMAGE_MODALITY, ignoreCase = true) } ||
                    id.isDedicatedOpenAiImageModel() ||
                    imageGenRegex.containsMatchIn(combined)
            RelayMultimodalCapability.IMAGE_EDIT ->
                model.supportsImageEditing == true ||
                    imageEditRegex.containsMatchIn(combined)
            RelayMultimodalCapability.VIDEO_GEN ->
                model.outputModalities.any { it.equals("video", ignoreCase = true) } ||
                    videoGenRegex.containsMatchIn(combined)
            RelayMultimodalCapability.MUSIC_GEN ->
                model.outputModalities.any { it.equals("music", ignoreCase = true) } ||
                    musicGenRegex.containsMatchIn(combined)
            RelayMultimodalCapability.TTS ->
                (model.inputModalities.any { it.equals(Model.TEXT_MODALITY, ignoreCase = true) } &&
                    model.outputModalities.any { it.equals("audio", ignoreCase = true) }) ||
                    ttsRegex.containsMatchIn(combined)
            RelayMultimodalCapability.ASR ->
                (model.inputModalities.any { it.equals("audio", ignoreCase = true) } &&
                    model.outputModalities.any { it.equals(Model.TEXT_MODALITY, ignoreCase = true) }) ||
                    asrRegex.containsMatchIn(combined)
            RelayMultimodalCapability.OCR ->
                ocrRegex.containsMatchIn(combined)
            RelayMultimodalCapability.EMBEDDING ->
                embeddingRegex.containsMatchIn(combined)
            RelayMultimodalCapability.RERANK ->
                rerankRegex.containsMatchIn(combined)
            RelayMultimodalCapability.WEB_SEARCH ->
                webSearchRegex.containsMatchIn(combined)
        }
    }

    fun detectCapabilitiesFromModels(
        models: List<Model>,
    ): Pair<Set<RelayMultimodalCapability>, Map<RelayMultimodalCapability, String>> {
        val enabledCaps = linkedSetOf<RelayMultimodalCapability>()
        val chosenModels = linkedMapOf<RelayMultimodalCapability, String>()
        val activeModels = models.filter { it.isEnabled && it.modelId.isNotBlank() }
        for (model in activeModels) {
            for (capability in RelayMultimodalCapability.entries) {
                if (matchesCapability(model, capability)) {
                    enabledCaps += capability
                    chosenModels.putIfAbsent(capability, model.modelId.trim())
                }
            }
        }
        return enabledCaps to chosenModels
    }

    /**
     * Lightweight remote model-list probe using the host catalog with fallback to cached
     * provider models, persisting the detected capabilities in SharedPreferences.
     */
    suspend fun detectAndSave(
        context: Context,
        provider: ProviderSetting,
        fetchRemote: Boolean = true,
        nowMillis: Long = System.currentTimeMillis(),
    ): RelayDetectionResult {
        val remoteModels = if (fetchRemote && provider.hasUsableConnection()) {
            val result = checkNotNull(host) { "Relay catalog not initialized" }.fetch(provider)
            result.exceptionOrNull()?.let { failure ->
                if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
            }
            result.getOrNull()
        } else {
            null
        }
        val merged = buildList {
            val seen = hashSetOf<String>()
            remoteModels.orEmpty().forEach { model ->
                if (seen.add(model.modelId.lowercase())) add(model)
            }
            provider.models.forEach { model ->
                if (seen.add(model.modelId.lowercase())) add(model)
            }
        }
        val (detectedCaps, detectedModels) = detectCapabilitiesFromModels(merged)
        val existing = get(context, provider.id)
        val mergedCaps = if (existing != null) existing.enabledCapabilities + detectedCaps else detectedCaps
        val mergedModels = buildMap {
            putAll(detectedModels)
            existing?.capabilityModels?.forEach { (cap, modelId) ->
                if (modelId.isNotBlank()) put(cap, modelId)
            }
        }
        currentCoroutineContext().ensureActive()
        val saved = save(
            context,
            RelayProviderCapabilities(
                providerId = provider.id,
                enabledCapabilities = mergedCaps,
                capabilityModels = mergedModels,
                autoDetectedAt = nowMillis,
            ),
        )
        return RelayDetectionResult(
            capabilities = saved,
            inspectedModelCount = merged.size,
            usedRemoteFetch = remoteModels != null,
        )
    }

    fun defaultPlaceholderModel(capability: RelayMultimodalCapability): String = when (capability) {
        RelayMultimodalCapability.IMAGE_GEN -> "gpt-image-1"
        RelayMultimodalCapability.IMAGE_EDIT -> "gpt-image-1"
        RelayMultimodalCapability.VIDEO_GEN -> "sora-2"
        RelayMultimodalCapability.MUSIC_GEN -> "suno-v4"
        RelayMultimodalCapability.TTS -> "tts-1"
        RelayMultimodalCapability.ASR -> "whisper-1"
        RelayMultimodalCapability.OCR -> "deepseek-ocr"
        RelayMultimodalCapability.EMBEDDING -> "text-embedding-3-large"
        RelayMultimodalCapability.RERANK -> "bge-reranker-v2-m3"
        RelayMultimodalCapability.WEB_SEARCH -> "sonar-pro"
    }

    private fun sanitize(entry: RelayProviderCapabilities): RelayProviderCapabilities {
        val cleanModels = entry.capabilityModels
            .filterKeys { it in entry.enabledCapabilities }
            .mapValues { (_, value) -> value.trim() }
            .filterValues { it.isNotEmpty() }
        return entry.copy(
            providerId = entry.providerId.trim(),
            capabilityModels = cleanModels,
        )
    }
}
