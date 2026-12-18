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
            roundConfig, AgentModelAssistantScreenContextProjection.project(projected), tools, sessionId, purpose,
            contextOutputTokenCeiling = if (purpose.acceptsSteering) null else
                AgentModelContextBudgetPolicy.outputReserveTokens(roundConfig.knownContextWindow),
        )
    }

    fun discardAttemptReasoning() {
        accumulatedReasoning.setLength(reasoningStart)
    }

    /** Observe before validation, so a rejected hosted call still prevents unsafe replay. */
    fun observe(
        event: ProviderEvent,
        outputStarted: () -> Unit,
        hostedStarted: () -> Unit,
        hostedResult: () -> Unit,
        inputTokens: (Int?) -> Unit,
    ): Boolean {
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
                val calls = AgentConversationCodec.parseLiveToolCalls(message, endpoint)
                ModelReplyValidation.checkDecoded(purpose, response.stopReason, calls.isNotEmpty())
                val media = ProviderMediaOutput.decodeFiles(message)
                if (calls.isEmpty() && media.isEmpty() && recoveries < limit &&
                    PromptRefusalRecovery.detectFalseRefusal(message.optString("content"))
                ) {
                    recover(userText, ++recoveries)
                    continue
                }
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
