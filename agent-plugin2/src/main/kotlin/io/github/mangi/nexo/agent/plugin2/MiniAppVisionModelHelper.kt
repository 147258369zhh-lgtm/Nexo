package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AssistantBlockKind
import io.github.mangi.nexo.agent.model.AssistantStopReason
import io.github.mangi.nexo.agent.model.ModelCandidateRouteRequest
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.model.ModelProvider
import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.data.model.hasUsableConnection
import io.github.mangi.nexo.data.model.isChatModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MiniAppVisionModelHelper<C : ModelCallControl>(
    private val currentConfig: suspend () -> ModelConfig?,
    private val fallbackConfig: suspend () -> ModelConfig?,
    private val route: suspend (ModelConfig, ModelCandidateRouteRequest) -> ModelConfig?,
    private val allProviders: suspend () -> List<ProviderSetting>,
    private val selectModel: suspend (String) -> ModelConfig?,
    private val restrict: (ModelConfig, String) -> ModelConfig,
    private val newController: () -> C,
    private val provider: (ModelConfig) -> ModelProvider<C>,
    private val recordUsage: (ModelConfig, AgentTokenUsage?, Long, Boolean) -> Unit,
) : MiniAppVisionModelInvoker {
    suspend fun resolvePrimaryOrFallbackConfig(): ModelConfig? =
        runCatching { currentConfig() }.getOrNull()
            ?: runCatching { fallbackConfig() }.getOrNull()

    override suspend fun generate(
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
        val restricted = restrict(targetConfig, request.systemPrompt)
        val userMsg = AgentConversationCodec.userMessage(request.userPrompt, request.images)
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", request.systemPrompt))
            .put(userMsg)
        val startedAt = System.currentTimeMillis()
        var usage: AgentTokenUsage? = null
        val controller = newController()
        val streamed = StringBuilder()
        val outputCeiling = request.maxTokens.coerceIn(MiniAppModelImages.MIN_MAX_TOKENS, MiniAppModelImages.MAX_OUTPUT_TOKENS)
        val response = provider(restricted).complete(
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
        recordUsage(restricted, usage, System.currentTimeMillis() - startedAt, response.stopReason == AssistantStopReason.END_TURN)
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
            route(
                primary,
                ModelCandidateRouteRequest(
                    estimatedInputTokens = (promptChars / 3).coerceAtLeast(256),
                    requiredVision = true,
                ),
            )
        }.getOrNull()
        if (routed != null && routed.supportsImageInput) return routed
        val providers = runCatching {
            allProviders()
        }.getOrDefault(emptyList())
        val fallbackVision = providers
            .asSequence()
            .filter { it.isEnabled && it.hasUsableConnection() }
            .flatMap { p -> p.models.asSequence().filter { it.isEnabled && it.isChatModel() && it.supportsVision } }
            .firstOrNull()
        if (fallbackVision != null) {
            val candidate = runCatching {
                selectModel(fallbackVision.id)
            }.getOrNull()
            if (candidate != null) return candidate
        }
        throw Plugin2InvocationDenied(
            "当前模型不支持图片视觉理解，请在 Nexo 模型设置中启用支持视觉的模型或配置视觉回退模型",
            "PLUGIN2_VISION_MODEL_UNAVAILABLE",
        )
    }
}
