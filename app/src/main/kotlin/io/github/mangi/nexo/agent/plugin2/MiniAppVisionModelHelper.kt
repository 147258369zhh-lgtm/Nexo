package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AssistantBlockKind
import io.github.mangi.nexo.agent.model.AssistantStopReason
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeRequestConfigResolver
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

/**
 * Multimodal model routing (text + vision images, up to 8192 output tokens) and benign map-tile
 * RL4 detection helpers kept separate so [MiniAppCapabilityBroker] stays concise and readable.
 */
internal object MiniAppVisionModelHelper {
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
        val restricted = AgentRuntimeRequestConfigResolver.restrictedConfig(targetConfig, request.systemPrompt)
        val userMsg = AgentConversationCodec.userMessage(request.userPrompt, request.images)
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", request.systemPrompt))
            .put(userMsg)
        val startedAt = System.currentTimeMillis()
        var usage: io.github.mangi.nexo.agent.runtime.AgentTokenUsage? = null
        val controller = AgentRunController()
        val streamed = StringBuilder()
        val outputCeiling = request.maxTokens.coerceIn(MiniAppModelImages.MIN_MAX_TOKENS, MiniAppModelImages.MAX_OUTPUT_TOKENS)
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
            prices = ::AgentTokenPriceStore,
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
