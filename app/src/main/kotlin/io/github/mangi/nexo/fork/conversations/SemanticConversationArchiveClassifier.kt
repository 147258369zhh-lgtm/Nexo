package io.github.mangi.nexo.fork.conversations

import io.github.mangi.nexo.agent.model.completeSuspend

import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import android.content.Context
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AssistantStopReason
import io.github.mangi.nexo.agent.model.ConversationArchiveClassification
import io.github.mangi.nexo.agent.model.ConversationArchiveDecision
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.model.SemanticArchiveCategory
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.agent.runtime.mergeCumulative
import io.github.mangi.nexo.application.model.BackgroundLightSubtask
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.ReasoningEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight stateless classifier assigning conversations to SemanticArchiveCategory.
 * Uses cached classifications per (conversationId, lastActiveAt, messageCount) and falls back
 * gracefully to deterministic offline heuristics if no remote text model is available.
 */
internal class SemanticConversationArchiveClassifier(
    private val providerFor: (ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    private val timeoutMs: Long = TIMEOUT_MS,
) : ConversationArchiveClassifier {
    override suspend fun classify(
        context: Context,
        conversationId: String,
        title: String,
        lastActiveAt: Long,
        messageCount: Int,
        ageDays: Int,
        excerpts: List<String>,
    ): ConversationArchiveDecision {
        readCache(context, conversationId, lastActiveAt, messageCount)?.let { return it }

        val config = withContext(Dispatchers.IO) {
            NexoModelCatalog.resolveBackgroundLightConfig(BackgroundLightSubtask.ARCHIVE_CLASSIFICATION)
        }
        val modelDecision = if (config != null && isEligibleModel(config)) {
            classifyWithModel(context, conversationId, config, title, messageCount, ageDays, excerpts)
        } else {
            null
        }
        val finalDecision = modelDecision
            ?: ConversationArchiveClassification.heuristicClassify(title, messageCount, ageDays, excerpts)
        writeCache(context, conversationId, lastActiveAt, messageCount, finalDecision)
        return finalDecision
    }

    private fun isEligibleModel(config: ModelConfig): Boolean =
        !config.isEmbeddedLocalTextModel() &&
            config.openAiEndpointMode != EmbeddedMagpieConnection.MODE &&
            config.openAiEndpointMode != EmbeddedMagpieConnection.GATEWAY_MODE

    private suspend fun classifyWithModel(
        context: Context,
        conversationId: String,
        config: ModelConfig,
        title: String,
        messageCount: Int,
        ageDays: Int,
        excerpts: List<String>,
    ): ConversationArchiveDecision? {
        if (!requestSlots.tryAcquire()) return null
        return try {
            withTimeoutOrNull(timeoutMs) {
                complete(context, conversationId, config, title, messageCount, ageDays, excerpts)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        } finally {
            requestSlots.release()
        }
    }

    private suspend fun complete(
        context: Context,
        conversationId: String,
        config: ModelConfig,
        title: String,
        messageCount: Int,
        ageDays: Int,
        excerpts: List<String>,
    ): ConversationArchiveDecision? = coroutineScope {
        val efforts = config.reasoningCapabilities?.supportedEfforts.orEmpty()
        val effort = when {
            efforts.isEmpty() || ReasoningEffort.OFF in efforts -> ReasoningEffort.OFF
            else -> efforts.filter { it != ReasoningEffort.DEFAULT }.minByOrNull(ReasoningEffort::rank)
                ?: ReasoningEffort.DEFAULT
        }
        val promptMessages = ConversationArchiveClassification.buildArchiveClassificationMessages(
            title = title,
            messageCount = messageCount,
            ageDays = ageDays,
            excerpts = excerpts,
        )
        val systemPrompt = promptMessages.firstOrNull { it.role == "system" }?.content.orEmpty()
        val restricted = config.copy(
            systemPrompt = systemPrompt,
            supportsTools = false,
            supportsImageInput = false,
            hostedWebSearchEnabled = false,
            supportsSearchSuggestions = false,
            terminalTools = false,
            browserTools = false,
            deviceDirectTools = false,
            deviceSensitiveReadTools = false,
            deviceSensitiveActionTools = false,
            subagentTools = false,
            autoCompactionEnabled = false,
            extraBodyJson = "",
            customBody = emptyList(),
            reasoningEffort = effort,
            thinkingEnabled = effort.enablesReasoning,
        )
        val messages = JSONArray().apply {
            promptMessages.forEach { put(JSONObject().put("role", it.role).put("content", it.content)) }
        }
        val controller = AgentRunController()
        val work = async(Dispatchers.IO) {
            val startedNs = System.nanoTime()
            var usage: AgentTokenUsage? = null
            val response = providerFor(restricted).completeSuspend(
                ProviderRequest(
                    config = restricted,
                    messages = messages,
                    tools = JSONArray(),
                    purpose = ProviderRequestPurpose.TITLE_GENERATION,
                    contextOutputTokenCeiling = 160,
                ),
                controller,
            ) { event ->
                if (event is ProviderEvent.Usage) {
                    usage = usage?.mergeCumulative(event.usage) ?: event.usage
                }
            }
            val elapsedMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            AgentRunMetricsStore.recordUtilityModelUsage(
                prices = ::AgentTokenPriceStore,
                operation = "archive_classification",
                providerId = config.providerId,
                modelId = config.model,
                modelName = config.modelDisplayName.ifBlank { config.model },
                usage = usage,
                durationMs = elapsedMs,
                succeeded = response.stopReason == AssistantStopReason.END_TURN,
                context = context,
                conversationId = conversationId,
            )
            val message = response.assistantMessage
            if (response.stopReason != AssistantStopReason.END_TURN) return@async null
            val content = message.opt("content") as? String ?: return@async null
            ConversationArchiveClassification.parseArchiveClassification(content)
        }
        try {
            work.await()
        } finally {
            controller.cancel()
        }
    }

    companion object {
        private const val CACHE_PREFS = "nexo_semantic_archive_cache_v1"
        private const val TIMEOUT_MS = 10_000L
        private val requestSlots = Semaphore(2)

        internal fun cacheKey(conversationId: String, lastActiveAt: Long, messageCount: Int): String =
            "$conversationId:$lastActiveAt:$messageCount"

        internal fun readCache(
            context: Context,
            conversationId: String,
            lastActiveAt: Long,
            messageCount: Int,
        ): ConversationArchiveDecision? {
            val raw = io.github.mangi.nexo.storage.MigratedPreferences.open(context, CACHE_PREFS)
                .getString(conversationId, null).orEmpty()
            if (raw.isBlank()) return null
            return runCatching {
                val obj = JSONObject(raw)
                if (obj.optLong("lastActiveAt") != lastActiveAt || obj.optInt("messageCount") != messageCount) {
                    return null
                }
                val cat = SemanticArchiveCategory.fromWire(obj.optString("category")) ?: return null
                ConversationArchiveDecision(
                    category = cat,
                    confidence = obj.optDouble("confidence", 0.7).toFloat().coerceIn(0f, 1f),
                    reason = obj.optString("reason").ifBlank { cat.displayLabel },
                )
            }.getOrNull()
        }

        internal fun writeCache(
            context: Context,
            conversationId: String,
            lastActiveAt: Long,
            messageCount: Int,
            decision: ConversationArchiveDecision,
        ) {
            val payload = JSONObject()
                .put("lastActiveAt", lastActiveAt)
                .put("messageCount", messageCount)
                .put("category", decision.category.wireValue)
                .put("confidence", decision.confidence.toDouble())
                .put("reason", decision.reason)
                .toString()
            io.github.mangi.nexo.storage.MigratedPreferences.open(context, CACHE_PREFS)
                .edit()
                .putString(conversationId, payload)
                .apply()
        }
    }
}
