package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_KIND
import io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER
import io.github.mangi.nexo.agent.prompt.PromptKillReasoningHelper
import io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery
import io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import org.json.JSONArray
import org.json.JSONObject

/** One logical reply. The run owner supplies the retry budget and guards external effects. */
class ModelTurn(
    private val messages: JSONArray,
    config: ModelConfig,
    private val sessionId: String,
    private val purpose: ProviderRequestPurpose,
    private val promptInjection: ResolvedPromptInjection,
    private val accumulatedReasoning: StringBuilder,
    private val presentReply: Boolean,
    private val hostedRead: Boolean,
    onDeviceOnly: Boolean,
    initialTools: JSONArray,
    precedingTools: JSONArray?,
    refreshTools: () -> JSONArray,
    filterPublished: (JSONArray) -> JSONArray,
    localChatSelection: ((JSONArray, String) -> JSONArray)?,
) {
    private val generationWindow = GenerationWindow()
    private val roundConfig = PromptKillReasoningHelper.applyKillReasoning(
        if (config.hostedWebSearchEnabled && (onDeviceOnly || !hostedRead)) {
            config.copy(hostedWebSearchEnabled = false)
        } else config,
        promptInjection.protocolCompat,
    )
    val tools = turnTools(
        messages, purpose, initialTools, precedingTools, refreshTools, filterPublished, localChatSelection,
    )
    val toolNames = tools.toolNames()
    private var reasoningStart = accumulatedReasoning.length
    private var attemptReasoningTokens = 0
    private var attemptHostedTool = false
    private var attemptThinking = false
    private var thinkingRecovery = false

    data class Reply(
        val round: Int,
        val response: ProviderResponse,
        val artifacts: List<RunArtifactReference>,
        val reasoning: String,
        val tools: JSONArray,
        val calls: List<AgentToolProtocol.ToolCall>,
    )

    fun prepare(initialRound: Int, projectRole: (JSONArray, Boolean) -> JSONArray): ProviderRequest {
        PromptRuntimeHooks.applyLoopRoundReminder(messages, initialRound, promptInjection)
        val projected = projectRole(messages, promptInjection.composition != null)
        return ProviderRequest(
            roundConfig, AssistantScreenContextProjection.project(historicalToolProjection(projected)), tools, sessionId, purpose,
            thinkingRecovery = thinkingRecovery,
            contextOutputTokenCeiling = if (purpose.acceptsSteering) null else
                AgentModelContextBudgetPolicy.outputReserveTokens(roundConfig.knownContextWindow),
        )
    }

    fun discardAttemptReasoning() {
        accumulatedReasoning.setLength(reasoningStart)
    }

    fun generationTokensPerSecond(): Double? = generationWindow.tokensPerSecond()

    /** Observe before validation, so a rejected hosted call still prevents unsafe replay. */
    fun observe(
        event: ProviderEvent,
        outputStarted: () -> Unit,
        hostedStarted: () -> Unit,
        hostedResult: () -> Unit,
        inputTokens: (Int?) -> Unit,
    ): Boolean {
        generationWindow.observe(event)
        if (event is ProviderEvent.RequestStarted) {
            attemptReasoningTokens = 0
            attemptHostedTool = false
            attemptThinking = false
        }
        if ((event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.THINKING && event.delta.isNotBlank()) ||
            (event is ProviderEvent.BlockEnd && event.kind == AssistantBlockKind.THINKING && event.content.isNotBlank())
        ) attemptThinking = true
        if (event is ProviderEvent.Usage) {
            attemptReasoningTokens = maxOf(attemptReasoningTokens, event.usage.reasoningTokens ?: 0)
        }
        if (event is ProviderEvent.HostedToolStarted || event is ProviderEvent.HostedToolFinished) {
            attemptHostedTool = true
        }
        // A block header alone can precede the request or prefill.
        if (event is ProviderEvent.BlockDelta || event is ProviderEvent.HostedToolStarted ||
            event is ProviderEvent.SearchSuggestions
        ) outputStarted()
        if (event is ProviderEvent.HostedToolStarted) {
            hostedStarted()
            if (!hostedRead) throw AgentModelFailure(
                "WORKFLOW_HOSTED_TOOL_UNEXPECTED", false,
                "模型在工作流准备阶段启动了未开放的托管工具，本轮未采纳其结果。",
            )
        }
        ModelReplyValidation.checkEvent(purpose, event)
        if (event is ProviderEvent.HostedToolFinished && event.success) hostedResult()
        if (event is ProviderEvent.Usage) inputTokens(event.contextInputTokens)
        if (event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.THINKING) {
            accumulatedReasoning.append(event.delta)
        }
        return presentReply || !event.isReplyContent()
    }

    suspend fun complete(
        endpoint: EndpointKind,
        compact: suspend (JSONArray) -> Unit,
        throwIfCancelled: () -> Unit,
        captureModelMedia: (Int, List<ProviderMediaOutput.DecodedFile>) -> List<RunArtifactReference>,
        request: suspend () -> ModelRequestRetry.Result,
    ): Reply {
        if (purpose.allowsTools) compact(tools)
        reasoningStart = accumulatedReasoning.length
        val compat = promptInjection.protocolCompat
        val limit = if (purpose == ProviderRequestPurpose.CHAT && presentReply &&
            !SignedToolContext.hasPendingResponse(messages)
        ) compat.refusalRetryLimit.coerceIn(0, 2) else 0
        val userText = latestUserTextForRecovery(messages)
        var recoveries = 0
        try {
            while (true) {
                val result = try {
                    request()
                } catch (failure: AgentModelFailure) {
                    val filtered = failure.code == "MODEL_CONTENT_FILTER" ||
                        AgentModelFailure.transport(failure)?.code == "MODEL_CONTENT_FILTER"
                    if (!filtered || !compat.retryOnContentFilter || recoveries >= limit) throw failure
                    recover(userText, ++recoveries)
                    continue
                }
                throwIfCancelled()
                val response = result.response
                val message = response.assistantMessage
                if (response.stopReason == AssistantStopReason.CONTENT_FILTER) {
                    ModelReplyValidation.checkResponse(purpose, response)
                }
                val calls = AgentConversationCodec.parseLiveToolCalls(message, endpoint)
                ModelReplyValidation.checkDecoded(purpose, response.stopReason, calls.isNotEmpty())
                val media = ProviderMediaOutput.decodeFiles(message)
                val emptyStop = response.stopReason == AssistantStopReason.END_TURN &&
                    message.optString("content").let { it.isBlank() || it == "null" } &&
                    calls.isEmpty() && (message.optJSONArray("tool_calls")?.length() ?: 0) == 0 &&
                    media.isEmpty() && !attemptHostedTool && !message.optBoolean(PROVIDER_OTHER_RELAY_OUTPUT) &&
                    !message.has("error") && !message.has("refusal") && !message.has("stop_details")
                val hasThinking = message.optString("reasoning_content").let { it.isNotBlank() && it != "null" } ||
                    accumulatedReasoning.substring(reasoningStart).isNotBlank() || attemptReasoningTokens > 0 || attemptThinking
                if (emptyStop && (thinkingRecovery || hasThinking) && purpose == ProviderRequestPurpose.CHAT) {
                    if (thinkingRecovery || SignedToolContext.hasPendingResponse(messages)) {
                        throw AgentModelFailure("MODEL_THINKING_EMPTY", false,
                            "模型完成思考后未输出正文。请调高单次输出上限，或关闭、调低思考强度后重试。")
                    }
                    thinkingRecovery = true
                    discardAttemptReasoning()
                    messages.put(JSONObject().put("role", "user")
                        .put("content", "请根据已有上下文继续，直接输出最终结论。")
                        .put(PROMPT_INJECTION_MARKER, true)
                        .put(PROMPT_INJECTION_KIND, PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY))
                    continue
                }
                if (calls.isEmpty() && media.isEmpty() && recoveries < limit &&
                    PromptRefusalRecovery.detectFalseRefusal(message.optString("content"))
                ) {
                    recover(userText, ++recoveries)
                    continue
                }
                ModelReplyValidation.checkResponse(purpose, response)
                val artifacts = capture(result.round, message, calls, media, captureModelMedia)
                val reasoning = message.optString("reasoning_content")
                if (reasoning.isNotBlank() && accumulatedReasoning.length == reasoningStart) {
                    accumulatedReasoning.append(reasoning)
                }
                return Reply(result.round, response, artifacts, reasoning, tools, calls)
            }
        } finally {
            PromptRefusalRecovery.stripRecoveryMessages(messages)
        }
    }

    private fun recover(userText: String, attempt: Int) {
        discardAttemptReasoning()
        PromptRefusalRecovery.stripRecoveryMessages(messages)
        messages.put(
            JSONObject().put("role", "user")
                .put("content", PromptRefusalRecovery.buildNeutralRecoveryHint(userText, attempt))
                .put(PROMPT_INJECTION_MARKER, true)
                .put(PROMPT_INJECTION_KIND, PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY),
        )
    }

    private fun capture(
        round: Int,
        assistantMessage: JSONObject,
        toolCalls: List<AgentToolProtocol.ToolCall>,
        media: List<ProviderMediaOutput.DecodedFile>,
        captureModelMedia: (Int, List<ProviderMediaOutput.DecodedFile>) -> List<RunArtifactReference>,
    ): List<RunArtifactReference> {
        val modelArtifacts = if (media.isEmpty() || !presentReply) emptyList() else captureModelMedia(round, media)
        if (presentReply && media.isNotEmpty() && modelArtifacts.isEmpty() && assistantMessage.optString("content").isBlank() && toolCalls.isEmpty()) {
            throw AgentModelFailure("MODEL_MEDIA_CAPTURE_FAILED", false, "模型返回的媒体未能保存，请重试。")
        }
        if (modelArtifacts.isNotEmpty() && assistantMessage.optString("content").isBlank() && toolCalls.isEmpty()) {
            // Keep a readable transcript and terminal result for a media-only response.
            assistantMessage.put("content", modelArtifacts.joinToString("\n") { it.name })
        }
        return modelArtifacts
    }
}
