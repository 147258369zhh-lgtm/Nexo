package io.github.mangi.nexo.agent.plugin2

import android.util.Base64
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AssistantBlockKind
import io.github.mangi.nexo.agent.model.AssistantStopReason
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeModelTasks
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import java.net.URI
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class MiniAppModelGenerateRequest(
    val systemPrompt: String,
    val userPrompt: String,
    val images: List<AgentToolProtocol.ModelImage> = emptyList(),
    val maxTokens: Int = MiniAppVisionModelHelper.DEFAULT_MAX_TOKENS,
)

internal fun interface MiniAppVisionModelInvoker {
    suspend fun generate(
        request: MiniAppModelGenerateRequest,
        onChunk: (String) -> Unit,
    ): String
}

/**
 * Multimodal model routing (text + vision images, up to 8192 output tokens) and benign map-tile
 * RL4 detection helpers kept separate so [MiniAppCapabilityBroker] stays concise and readable.
 */
internal object MiniAppVisionModelHelper {
    const val DEFAULT_MAX_TOKENS = 4096
    const val MIN_MAX_TOKENS = 128
    const val MAX_OUTPUT_TOKENS = 8192
    private const val MAX_IMAGES_PER_REQUEST = 6
    private const val MAX_IMAGE_BASE64_CHARS = 4 * 1024 * 1024

    private val DATA_IMAGE_URI_PREFIX = Regex("^data:image/(?:png|jpeg|jpg|webp|gif);base64,", RegexOption.IGNORE_CASE)
    private val MAP_TILE_HOST_SUFFIXES = listOf(
        ".is.autonavi.com",
        ".tile.openstreetmap.org",
        ".basemaps.cartocdn.com",
        ".map.bdimg.com",
        ".map.gtimg.com",
        ".tianditu.gov.cn",
    )
    private val MAP_TILE_EXACT_HOSTS = setOf(
        "tile.openstreetmap.org",
        "tile.opentopomap.org",
        "mt0.google.com", "mt1.google.com", "mt2.google.com", "mt3.google.com",
    )
    private val SLIPPY_TILE_PATH = Regex("""(?:/\d{1,2}/\d+/\d+\.(?:png|jpe?g|webp|pbf|mvt)|/appmaptile\b|/vt/lyrs=)""", RegexOption.IGNORE_CASE)
    private val LOCATION_QUERY_KEY_REGEX = Regex("""(?:^|[?&])(?:lat|lng|lon|latitude|longitude|location|coords|coord|gps)=""", RegexOption.IGNORE_CASE)

    fun parseModelImages(params: JSONObject): List<AgentToolProtocol.ModelImage> {
        val rawItems = mutableListOf<Any?>()
        params.optJSONArray("images")?.let { arr ->
            require(arr.length() <= MAX_IMAGES_PER_REQUEST) { "单次最多附加 $MAX_IMAGES_PER_REQUEST 张图片" }
            for (i in 0 until arr.length()) rawItems += arr.opt(i)
        }
        if (rawItems.isEmpty() && params.has("image") && !params.isNull("image")) {
            rawItems += params.opt("image")
        }
        return rawItems.mapNotNull(::parseSingleImage)
    }

    private fun parseSingleImage(raw: Any?): AgentToolProtocol.ModelImage? {
        val (value, explicitMime) = when (raw) {
            is String -> raw.trim() to null
            is JSONObject -> {
                val dataUrl = raw.optString("dataUrl").ifBlank { raw.optString("url") }.trim()
                val base64 = raw.optString("base64").trim()
                val mime = raw.optString("mimeType").trim().takeIf(String::isNotBlank)
                (dataUrl.ifBlank { base64 }) to mime
            }
            else -> return null
        }
        if (value.isEmpty()) return null
        val normalizedRef: String
        val mimeType: String
        val approxBytes: Int
        if (DATA_IMAGE_URI_PREFIX.containsMatchIn(value)) {
            val b64Part = value.substringAfter("base64,", "")
            require(b64Part.isNotEmpty() && b64Part.length <= MAX_IMAGE_BASE64_CHARS) { "图片数据超出 3MB 安全上限" }
            mimeType = value.substringAfter("data:").substringBefore(";").lowercase(Locale.ROOT)
            normalizedRef = value
            approxBytes = (b64Part.length * 3) / 4
        } else {
            val compact = value.replace(Regex("\\s+"), "")
            require(compact.length <= MAX_IMAGE_BASE64_CHARS) { "图片 Base64 数据超出安全上限" }
            val decoded = runCatching { Base64.decode(compact, Base64.DEFAULT) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("无效的图片 Base64 编码")
            mimeType = explicitMime?.takeIf { it.startsWith("image/", ignoreCase = true) }
                ?: sniffImageMime(decoded)
            normalizedRef = "data:$mimeType;base64,${Base64.encodeToString(decoded, Base64.NO_WRAP)}"
            approxBytes = decoded.size
        }
        return AgentToolProtocol.ModelImage(
            reference = normalizedRef,
            mimeType = mimeType,
            bytes = approxBytes,
            source = "plugin2_media",
            preserveOriginal = true,
        )
    }

    fun sniffImageMimeOrNull(bytes: ByteArray): String? = when {
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() -> "image/png"
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() -> "image/webp"
        bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() -> "image/gif"
        else -> null
    }

    fun sniffImageMime(bytes: ByteArray): String = sniffImageMimeOrNull(bytes) ?: "image/jpeg"

    suspend fun resolvePrimaryOrFallbackConfig(): ModelConfig? =
        runCatching { RuntimeConfigRepository.currentRuntimeConfig() }.getOrNull()
            ?: runCatching { RuntimeConfigRepository.entryTextRuntimeConfig(EntryTextModelRole.NOTEBOOK) }.getOrNull()

    suspend fun invokeHostModel(
        request: MiniAppModelGenerateRequest,
        onChunk: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val baseConfig = resolvePrimaryOrFallbackConfig()
            ?: error("请先在 Nexo 设置中配置可用的大模型")
        val targetConfig = if (request.images.isNotEmpty()) {
            resolveVisionCapableConfig(baseConfig, request.userPrompt.length)
        } else {
            baseConfig
        }
        val restricted = RuntimeModelTasks.restrictedConfig(targetConfig, request.systemPrompt)
        val userMsg = AgentConversationCodec.userMessage(request.userPrompt, request.images)
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", request.systemPrompt))
            .put(userMsg)
        val startedAt = System.currentTimeMillis()
        var usage: io.github.mangi.nexo.agent.runtime.AgentTokenUsage? = null
        val controller = AgentRunController()
        val streamed = StringBuilder()
        val outputCeiling = request.maxTokens.coerceIn(MIN_MAX_TOKENS, MAX_OUTPUT_TOKENS)
        val response = ProviderClientFactory.getClient(restricted).complete(
            ProviderRequest(
                config = restricted,
                messages = messages,
                tools = JSONArray(),
                purpose = ProviderRequestPurpose.MEMORY_EXTRACTION,
                contextOutputTokenCeiling = outputCeiling,
            ),
            controller,
        ) { event ->
            if (event is ProviderEvent.Usage) usage = event.usage
            if (event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.TEXT) {
                if (event.delta.isNotEmpty()) {
                    streamed.append(event.delta)
                    onChunk(event.delta)
                }
            }
        }
        io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore.recordUtilityModelUsage(
            operation = "plugin2_vision_llm",
            providerId = restricted.providerId,
            modelId = restricted.model,
            modelName = restricted.model,
            usage = usage,
            durationMs = System.currentTimeMillis() - startedAt,
            succeeded = response.stopReason == AssistantStopReason.END_TURN,
        )
        val finalMsg = response.assistantMessage
        val contentText = (finalMsg.opt("content") as? String).orEmpty()
        val combined = streamed.toString().ifBlank { contentText }
        if (combined.isBlank() && response.stopReason != AssistantStopReason.END_TURN) {
            error("模型生成未正常完成 (${response.stopReason})")
        }
        combined
    }

    private suspend fun resolveVisionCapableConfig(
        primary: ModelConfig,
        promptChars: Int,
    ): ModelConfig {
        if (primary.supportsImageInput) return primary
        val routed = runCatching {
            RuntimeConfigRepository.routeChatRuntimeConfig(
                primary = primary,
                primaryModelId = primary.model,
                requirements = ModelCandidateRouteRequest(
                    estimatedInputTokens = (promptChars / 3).coerceAtLeast(256),
                    requiredVision = true,
                ),
                pinned = false,
            ).selected?.config
        }.getOrNull()
        if (routed != null && routed.supportsImageInput) return routed
        val providers = runCatching {
            ProviderRepository.ensureBuiltInsMerged()
            ProviderRepository.allProviders()
        }.getOrDefault(emptyList())
        val fallbackVision = providers
            .asSequence()
            .filter { it.isEnabled && it.hasUsableConnection() }
            .flatMap { p -> p.models.asSequence().filter { it.isEnabled && it.isChatModel() && it.supportsVision }.map { p to it } }
            .firstOrNull()
        if (fallbackVision != null) {
            val candidate = runCatching {
                RuntimeConfigRepository.runtimeConfigForSelection(fallbackVision.second.id)
            }.getOrNull()
            if (candidate != null) return candidate
        }
        throw Plugin2InvocationDenied(
            "当前模型不支持图片视觉理解，请在 Nexo 模型设置中启用支持视觉的模型或配置视觉回退模型",
            "PLUGIN2_VISION_MODEL_UNAVAILABLE",
        )
    }

    /**
     * Allows declared map tile GETs to load cleanly after `location.get()` without spamming
     * RL4 popups when the request does NOT carry any body or raw GPS/GCJ-02 coordinates.
     */
    fun isBenignMapTileGet(
        record: Plugin2Record,
        uri: URI,
        httpMethod: String,
        params: JSONObject,
        lastLocation: MiniAppLocationSnapshot?,
    ): Boolean {
        if (httpMethod !in setOf("GET", "HEAD")) return false
        if (params.has("body") && !params.isNull("body") && params.optString("body").isNotBlank()) return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (host.isEmpty()) return false
        if (Plugin2RuntimeFenceEnforcer.matchedDeclaredDomainPattern(record, host) == null) return false

        val isKnownTileHost = host in MAP_TILE_EXACT_HOSTS || MAP_TILE_HOST_SUFFIXES.any { host.endsWith(it) }
        val rawPathAndQuery = buildString {
            append(uri.rawPath.orEmpty())
            uri.rawQuery?.takeIf(String::isNotBlank)?.let { append('?').append(it) }
        }
        val looksLikeTilePath = SLIPPY_TILE_PATH.containsMatchIn(rawPathAndQuery)
        if (!isKnownTileHost && !looksLikeTilePath) return false

        val query = uri.rawQuery.orEmpty()
        if (query.isNotEmpty() && LOCATION_QUERY_KEY_REGEX.containsMatchIn(query)) return false

        val headerText = params.optJSONObject("headers")?.toString().orEmpty()
        val haystack = "$rawPathAndQuery $headerText"
        if (lastLocation != null && containsCoordinateFingerprint(haystack, lastLocation)) {
            return false
        }
        return true
    }

    private fun containsCoordinateFingerprint(haystack: String, loc: MiniAppLocationSnapshot): Boolean {
        val tokens = listOf(loc.lat, loc.lng, loc.gcj02Lat, loc.gcj02Lng)
            .map { String.format(Locale.US, "%.3f", it) }
            .distinct()
        return tokens.any { token -> token.length >= 5 && haystack.contains(token) }
    }
}
