package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy
import io.github.zhh_lgtm.nexo.run.AgentTurnDriver
import io.github.zhh_lgtm.nexo.run.ParallelToolBatch
import io.github.zhh_lgtm.nexo.run.RunModelRound
import io.github.zhh_lgtm.nexo.run.RunSubagentGate
import io.github.zhh_lgtm.nexo.run.RunTurnContinuation
import io.github.zhh_lgtm.nexo.run.SubagentConcurrencyGate
import io.github.zhh_lgtm.nexo.run.ToolBatchDispatch
import io.github.zhh_lgtm.nexo.run.ToolBatchSlot
import org.json.JSONArray
import org.json.JSONObject

internal fun deferredForSteering(call: AgentModelClient.ToolCall) = AgentModelClient.ToolResult(
    JSONObject().put("ok", false).put("status", "not_executed").put("code", "USER_UPDATED_TASK")
        .put("message", "用户已补充要求，本次调用未执行。请结合最新要求和已有结果继续。").toString(),
    sensitive = AgentSensitiveToolPolicy.isSensitive(call.name),
)

/**
 * 单次 Agent run 的纯编排循环。
 *
 * 一次 assistant 响应及其完整工具批次构成一个 turn；
 * steering 在 turn 结束后注入；Run 预算控制每次模型请求、工具批次与总时长。
 */
internal class AgentLoop(
    private val config: AgentModelClient.ModelConfig,
    private val messages: JSONArray,
    private val tools: JSONArray,
    private val provider: AgentProviderClient,
    private val toolExecutor: AgentModelClient.ToolExecutor,
    private val runController: AgentRunController,
    private val traceFormatter: AgentTraceFormatter,
    private val onEvent: (AgentEvent) -> Unit,
    private val toolsForRound: (() -> JSONArray)? = null,
    private val lazyDiscovery: Boolean = false,
    private val embeddedModel: Boolean = false,
    private val modelRetry: AgentModelRetry = AgentModelRetry(),
    private val sessionId: String = java.util.UUID.randomUUID().toString(),
    private val transcript: JSONArray = JSONArray(),
    systemCount: Int = 0,
    private val operationId: String = sessionId,
    private val onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
    private val onTranscript: (List<AgentModelClient.ConversationMessage>) -> Unit = {},
    private val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    private val roleplayContext: RoleplayRunContext? = null,
    initialSupplementIndex: Int = 0,
    private val initialRound: Int = 1,
    private val metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
    private val budgetGuard: AgentRunBudgetGuard = AgentRunBudgetGuard(AgentRunBudgets.default(), initialRound),
    private val maxParallelAgents: Int = io.github.mangi.nexo.data.model.SubagentSettings.DEFAULT_MAX_PARALLEL_AGENTS,
    /** 本地 ToolDescriptor 决定的批次并发槽位；默认全部串行，未知工具不会被动并行。 */
    private val toolBatchSlot: (String) -> ToolBatchSlot = { ToolBatchSlot.SERIAL },
    private val compactionConfig: AgentModelClient.ModelConfig = config,
    private val compactionProvider: AgentProviderClient = provider,
    private val captureModelMedia: (Int, List<AgentModelClient.ToolFile>) -> List<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference> = { _, _ -> emptyList() },
    private val currentSystemCount: () -> Int = { systemCount },
    private val promptInjection: io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection = io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection(),
) {
    data class Result(
        val content: String,
        val reasoningContent: String,
        val sensitiveToolCallIds: Set<String>,
    )

    private data class ToolOutcome(
        val call: AgentModelClient.ToolCall,
        val result: AgentModelClient.ToolResult,
    )

    private var availableToolNames = emptySet<String>()
    private val accumulatedReasoning = StringBuilder()
    private val sensitiveToolCallIds = linkedSetOf<String>()
    private val toolBatchLock = Any()
    private var pendingToolImageMessage: JSONObject? = null
    private val modelRound = RunModelRound()
    private val context = AgentContextSession(
        config, messages, systemCount, operationId, provider, runController,
        { sensitiveToolCallIds }, onEvent, onContextSnapshot, { transcript.length() },
        roleplay = roleplayContext != null,
        metricsScope = metricsScope,
        compactionConfig = compactionConfig, compactionProvider = compactionProvider,
        currentSystemCount = currentSystemCount, compactionHookText = promptInjection.compactionHookText,
    )
    private var supplementIndex = initialSupplementIndex
    private var previousToolBatchSignature: List<String> = emptyList()
    private var repeatedToolBatchCount: Int = 0

    init {
        runController.dataBoundary.recordHistory(messages)
    }

    /** Capture the submitted assistant call before entering a potentially blocking input tool. */
    private suspend fun executeWithInvocation(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        val captured = if (call.name == "request_user_input" || call.name.startsWith("mcp_")) synchronized(toolBatchLock) {
            AgentConversationCodec.encodeTranscriptForStorage(AgentConversationCodec.transcript(messages, currentSystemCount(), sensitiveToolCallIds))
        } else ""
        return io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.withToolInvocationSuspend(
            io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.ToolInvocation(call.id, call.name, config.providerId, config.model, captured,
                hasLazyDiscovery = lazyDiscovery && availableToolNames.containsAll(NexoToolDiscoveryCatalog.NAMES),
                embeddedModel = embeddedModel, operationId = operationId),
        ) {
            // Recheck after any subagent admission wait, immediately before dispatch.
            if (steeringPending()) deferredForSteering(call) else toolExecutor.execute(call)
        }
    }

    private fun steeringPending() = purpose.acceptsSteering && runController.instructionsPending

    fun contextSnapshot(): AgentContextSnapshot? = context.snapshot()

    private fun appendMessage(message: JSONObject) {
        message.put("_nexo_history_run", operationId).put("_nexo_history_local", runController.isOnDeviceOnly)
        if (message.optString("role") in setOf("assistant", "tool")) {
            val origins = runController.dataBoundary.originNames()
            if (origins.isNotEmpty()) message.put(io.github.mangi.nexo.agent.runtime.RunDataBoundary.HISTORY_ORIGINS, JSONArray(origins.sorted()))
        }
        messages.put(message)
        transcript.put(message)
    }

    private var publishedTranscriptSize = 0

    private fun publishTranscript() {
        if (publishedTranscriptSize == transcript.length()) return
        onTranscript(AgentConversationCodec.transcript(transcript, 0, sensitiveToolCallIds))
        publishedTranscriptSize = transcript.length()
    }

    suspend fun compactOnly(selection: IntRange? = null, selections: List<IntRange> = emptyList()): Result {
        context.compact(force = true, selection = selection, selections = selections)
        return Result("", "", emptySet())
    }

    fun reasoningSnapshot(): String = accumulatedReasoning.toString().trim()

    fun sensitiveToolCallIdsSnapshot(): Set<String> = sensitiveToolCallIds.toSet()

    private data class TurnBody(
        val response: ProviderResponse,
        val artifacts: List<RunArtifactReference>,
        val reasoning: String,
        val tools: JSONArray,
    )

    suspend fun run(): Result {
        val workflow = runController.workflowPolicy?.takeIf { policy ->
            purpose.allowsTools && runController.executionIdentity?.runId?.value.let { it == null || it == policy.runId }
        }
        return AgentTurnDriver.run(
            initialRound = initialRound,
            acceptsSteering = purpose.acceptsSteering,
            trackFileChecks = purpose == ProviderRequestPurpose.CHAT && (workflow == null || workflow.mode == RunMode.CHAT),
            host = object : AgentTurnDriver.Host<TurnBody, AgentModelClient.ToolCall, ToolOutcome, Result> {
                private var precedingTools: JSONArray? = null

                override suspend fun beforeRound(round: Int) {
                    runController.awaitIfPaused()
                    if (runController.delegationOutdated) {
                        throw AgentModelFailure("PARENT_TASK_UPDATED", false, "主任务已收到新要求，请结合已返回的结果重新分工。")
                    }
                    budgetGuard.checkRound(round)
                }

                override suspend fun consumeSteering() = appendPendingSteeringMessage()
                override suspend fun consumeSteeringOrSeal() = appendPendingSteeringOrSeal()
                override suspend fun advanceWorkflow() = workflow?.nextInstruction()?.let(::appendWorkflowInstruction) != null

                override suspend fun requestModel(round: Int) = requestTurn(round, precedingTools, workflow).also {
                    precedingTools = it.body.tools
                }

                override suspend fun publishAssistant(reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>) =
                    acceptAssistant(reply)

                override suspend fun publishTranscript() = this@AgentLoop.publishTranscript()

                override suspend fun executeTools(
                    reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>,
                    onReceipt: suspend (ToolOutcome) -> Unit,
                ) = executeToolBatch(reply.round, reply.calls, reply.body.response.stopReason, onReceipt)

                override suspend fun onToolsSuspended(
                    reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>,
                    completedReceipts: List<ToolOutcome>,
                ) = sanitizeSuspendedToolBatch(reply, completedReceipts)

                override suspend fun recordReceipt(receipt: ToolOutcome) = appendToolReceipt(receipt)

                override suspend fun attachToolObservations(round: Int, receipts: List<ToolOutcome>) {
                    appendToolImages(round, receipts)
                    checkRepetitiveToolBatch(receipts)
                }

                override fun unanswered(receipt: ToolOutcome) = UserDecisionBarrier.isUnanswered(receipt.call, receipt.result)
                override fun fileCheck(receipt: ToolOutcome) =
                    if (workflow != null && workflow.mode != RunMode.CHAT) null else this@AgentLoop.fileCheck(receipt)
                override suspend fun checkStopped() = runController.throwIfStopped()

                override suspend fun guideOnUnchangedFiles() = appendWorkflowInstruction(
                    "连续检查了同一文件，元数据和版本均未变化。请根据已有回执交付；若任务还有未完成的步骤，请推进该步骤。",
                )

                override fun fail(reason: AgentTurnDriver.Failure): Nothing = throw when (reason) {
                    AgentTurnDriver.Failure.WORKFLOW_SETUP_INCOMPLETE -> AgentModelFailure(reason.name, false,
                        "运行尚未建立有效的计划或目标，未提交模型输出。")
                    AgentTurnDriver.Failure.WORKFLOW_INPUT_UNANSWERED -> AgentModelFailure(reason.name, false,
                        "没有收到所需的决定，任务已停止等待；可以在会话中补充决定后继续。")
                    AgentTurnDriver.Failure.FILE_CHECKS_NO_PROGRESS -> AgentModelFailure(reason.name, false,
                        "连续检查同一文件后仍无新结果。已保留本次工具回执，可继续未完成的步骤。")
                }

                override suspend fun enforceWorkflowCompletion() {
                    workflow?.incompleteOutcome()?.let { throw it }
                }

                override fun terminalContent(reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>): String {
                    val hadPrefill = hasTransientAssistantPrefill()
                    stripTransientAssistantPrefill()
                    val message = reply.body.response.assistantMessage
                    val rawContent = message.optString("content").trim()
                    val content = io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
                        .postProcessAssistantReply(rawContent, reply.round, hadPrefill, promptInjection).trim()
                    if (content != rawContent && content.isNotBlank()) message.put("content", content)
                    if ((content.isBlank() || content == "null") && reply.body.artifacts.isEmpty()) {
                        val finishReason = message.optString("finish_reason")
                        throw AgentModelFailure(
                            code = "MODEL_EMPTY_RESPONSE",
                            retryable = true,
                            message = "模型接口第 ${reply.round} 轮返回为空${finishReason.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()}",
                        )
                    }
                    return content
                }

                override suspend fun finish(reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>, content: String): Result {
                    if (purpose.allowsTools) context.compact(final = true, tools = reply.body.tools)
                    onEvent(AgentEvent.RunFinished(round = reply.round, contentChars = content.length))
                    return Result(content, reasoningSnapshot(), sensitiveToolCallIds.toSet())
                }
            },
        )
    }

    private suspend fun requestTurn(
        initialRound: Int,
        precedingTools: JSONArray?,
        workflow: WorkflowRunPolicy?,
    ): AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall> {
        val workflowRound = workflow?.beginModelRound()
        val presentReply = workflowRound?.presentReply != false
        val baseRoundConfig = if (config.hostedWebSearchEnabled &&
            (runController.isOnDeviceOnly || workflowRound?.hostedRead == false)) {
            config.copy(hostedWebSearchEnabled = false)
        } else config
        val roundConfig = io.github.mangi.nexo.agent.prompt.PromptKillReasoningHelper.applyKillReasoning(
            baseRoundConfig,
            promptInjection.protocolCompat,
        )

        // 带签名的工具链沿用发出调用时的请求前缀，工具链完成后再刷新目录。
        val candidatesForRound = if (SignedToolContext.hasPendingResponse(messages)) {
            precedingTools ?: tools
        } else if (purpose.allowsTools) {
            val candidates = toolsForRound?.invoke() ?: tools
            if (workflow == null || workflow.mode == RunMode.CHAT) candidates else JSONArray().also { visible ->
                for (index in 0 until candidates.length()) {
                    val schema = candidates.optJSONObject(index) ?: continue
                    val name = schema.optJSONObject("function")?.optString("name") ?: continue
                    // Discovery's metadata and activation do not grant or run the underlying tool.
                    if (name in NexoToolDiscoveryCatalog.NAMES || workflow.visible(name, NexoToolEffectClassifier.classify(name))) {
                        visible.put(schema)
                    }
                }
            }
        } else {
            JSONArray()
        }
        val roundTools = io.github.mangi.nexo.agent.runtime.OnDeviceToolBoundary.filterPublished(candidatesForRound, runController)
        availableToolNames = (0 until roundTools.length()).mapNotNullTo(mutableSetOf()) { index ->
            roundTools.optJSONObject(index)?.optJSONObject("function")?.optString("name")
        }
        publishTranscript()
        if (purpose.allowsTools) context.compact(tools = roundTools)
        val reasoningLengthBeforeRound = accumulatedReasoning.length
        val discardAttemptReasoning = { accumulatedReasoning.setLength(reasoningLengthBeforeRound) }
        val maxRefusalRetries = if (
            purpose == ProviderRequestPurpose.CHAT &&
            presentReply &&
            !SignedToolContext.hasPendingResponse(messages)
        ) {
            promptInjection.protocolCompat.refusalRetryLimit.coerceIn(0, 2)
        } else 0
        val retryOnFilter = promptInjection.protocolCompat.retryOnContentFilter && maxRefusalRetries > 0
        val latestUserTextForRecovery = run {
            var found = ""
            for (i in messages.length() - 1 downTo 0) {
                val m = messages.optJSONObject(i) ?: continue
                if (m.optString("role") == "user" && !m.optBoolean(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER)) {
                    val c = m.opt("content")
                    if (c is String && c.isNotBlank()) { found = c; break }
                }
            }
            found
        }
        var recoveryAttempt = 0
        try {
            while (true) {
                val completion = try {
                    modelRound.complete(
                        initialRound = initialRound,
                        allowsContextRecovery = purpose.allowsTools,
                        prepare = {
                            io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks.applyLoopRoundReminder(messages, initialRound, promptInjection)
                            AssistantScreenContextProjection.project(roleplayContext?.projectMessages(messages) ?: messages)
                        },
                        attempt = { requestRound, requestMessages, observations ->
                            modelRetry.complete(
                                initialRound = requestRound,
                                request = ProviderRequest(roundConfig, requestMessages, roundTools, sessionId, purpose,
                                    // Reserve room while compacting without imposing an output limit on interactive replies.
                                    contextOutputTokenCeiling = if (purpose.acceptsSteering) null else
                                        ContextBudgetPolicy.forCompaction(config.knownContextWindow).outputReserveTokens),
                                provider = provider,
                                controller = runController,
                                onEvent = { event ->
                                    if (event is AgentEvent.RoundStarted) {
                                        budgetGuard.checkRound(event.round)
                                        observations.attemptStarted()
                                    }
                                    onEvent(event)
                                },
                                onProviderEvent = { attemptRound, providerEvent ->
                                    if (providerEvent is ProviderEvent.BlockDelta || providerEvent is ProviderEvent.HostedToolStarted ||
                                        providerEvent is ProviderEvent.SearchSuggestions
                                    ) {
                                        // A block header can precede the request or prefill and does not prove output.
                                        observations.modelOutputStarted()
                                    }
                                    if (providerEvent is ProviderEvent.HostedToolStarted) {
                                        observations.hostedToolStarted()
                                        budgetGuard.beforeHostedToolCall()
                                        if (workflowRound?.hostedRead == false) {
                                            throw AgentModelFailure("WORKFLOW_HOSTED_TOOL_UNEXPECTED", false,
                                                "模型在工作流准备阶段启动了未开放的托管工具，本轮未采纳其结果。")
                                        }
                                    }
                                    ModelReplyValidation.checkEvent(purpose, providerEvent)
                                    if (providerEvent is ProviderEvent.HostedToolFinished && providerEvent.success) {
                                        runController.dataBoundary.recordHostedResult()
                                    }
                                    if (providerEvent is ProviderEvent.Usage) observations.observeInputTokens(providerEvent.contextInputTokens)
                                    if (providerEvent is ProviderEvent.BlockDelta && providerEvent.kind == AssistantBlockKind.THINKING) {
                                        accumulatedReasoning.append(providerEvent.delta)
                                    }
                                    if (presentReply || !providerEvent.isReplyContent()) {
                                        providerEvent.toAgentEvent(attemptRound)?.let(onEvent)
                                    }
                                },
                                discardAttemptReasoning = discardAttemptReasoning,
                            ).also { response ->
                                ModelReplyValidation.checkResponse(purpose, response.response)
                            }
                        },
                        isContextOverflow = { AgentModelFailure.transport(it)?.code == "CONTEXT_OVERFLOW" },
                        discardAttemptReasoning = discardAttemptReasoning,
                        compact = { context.compact(force = true, tools = roundTools) },
                        discardTransientObservation = ::discardPendingToolImageMessage,
                    )
                } catch (failure: AgentModelFailure) {
                    val isFilter = failure.code == "MODEL_CONTENT_FILTER" ||
                        AgentModelFailure.transport(failure)?.code == "MODEL_CONTENT_FILTER"
                    if (isFilter && retryOnFilter && recoveryAttempt < maxRefusalRetries) {
                        recoveryAttempt += 1
                        discardAttemptReasoning()
                        io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.stripRecoveryMessages(messages)
                        messages.put(
                            JSONObject()
                                .put("role", "user")
                                .put("content", io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.buildNeutralRecoveryHint(latestUserTextForRecovery, recoveryAttempt))
                                .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER, true)
                                .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_KIND, io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY),
                        )
                        continue
                    }
                    throw failure
                }
                context.observeInputTokens(completion.inputTokens)
                val round = completion.response.round
                val providerResponse = completion.response.response

                runController.throwIfCancelled()
                val assistantMessage = providerResponse.assistantMessage
                val toolCalls = AgentConversationCodec.parseLiveToolCalls(assistantMessage, provider.capabilities.endpoint)
                ModelReplyValidation.checkDecoded(purpose, providerResponse.stopReason, toolCalls.isNotEmpty())
                val assistantReasoning = assistantMessage.optString("reasoning_content")
                val media = ProviderMediaOutput.takeFiles(assistantMessage)
                if (toolCalls.isEmpty() && media.isEmpty() && recoveryAttempt < maxRefusalRetries &&
                    io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.detectFalseRefusal(assistantMessage.optString("content"))
                ) {
                    recoveryAttempt += 1
                    discardAttemptReasoning()
                    io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.stripRecoveryMessages(messages)
                    messages.put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.buildNeutralRecoveryHint(latestUserTextForRecovery, recoveryAttempt))
                            .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER, true)
                            .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_KIND, io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.PROMPT_KIND_REFUSAL_RECOVERY),
                    )
                    continue
                }
                val modelArtifacts = if (media.isEmpty() || !presentReply) emptyList() else captureModelMedia(round, media)
                if (presentReply && media.isNotEmpty() && modelArtifacts.isEmpty() && assistantMessage.optString("content").isBlank() && toolCalls.isEmpty()) {
                    throw AgentModelFailure("MODEL_MEDIA_CAPTURE_FAILED", false, "模型返回的媒体未能保存，请重试。")
                }
                if (modelArtifacts.isNotEmpty() && assistantMessage.optString("content").isBlank() && toolCalls.isEmpty()) {
                    // Keep a readable transcript and terminal result for a media-only response.
                    assistantMessage.put("content", modelArtifacts.joinToString("\n") { it.name })
                }
                if (
                    assistantReasoning.isNotBlank() &&
                    accumulatedReasoning.length == reasoningLengthBeforeRound
                ) {
                    accumulatedReasoning.append(assistantReasoning)
                }
                return AgentTurnDriver.Reply(round, presentReply, TurnBody(providerResponse, modelArtifacts, assistantReasoning, roundTools), toolCalls)
            }
        } finally {
            io.github.mangi.nexo.agent.prompt.PromptRefusalRecovery.stripRecoveryMessages(messages)
        }
    }

    private fun acceptAssistant(reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>) {
        val round = reply.round
        val presentReply = reply.present
        val toolCalls = reply.calls
        val assistantMessage = reply.body.response.assistantMessage
        val assistantReasoning = reply.body.reasoning
        val modelArtifacts = reply.body.artifacts
        // Strip transient assistant prefill before recording the real assistant turn so
        // multi-round tool loops never send adjacent assistant(prefill) + assistant(tool_calls).
        val hadPrefill = hasTransientAssistantPrefill()
        stripTransientAssistantPrefill()
        if (presentReply && toolCalls.isEmpty()) {
            val rawText = assistantMessage.optString("content")
            val processed = io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
                .postProcessAssistantReply(rawText, round, hadPrefill, promptInjection)
            if (processed != rawText) assistantMessage.put("content", processed)
        }
        appendMessage(
            AgentConversationCodec.assistantHistoryMessage(
                source = assistantMessage,
                toolCalls = toolCalls,
            ).apply {
                if (!presentReply) put("content", JSONObject.NULL)
                put("_nexo_message_id", "assistant-$operationId-$round")
                put("_nexo_source_model", CrossModelHistoryAdapter.modelKey(config))
                val imageRefs = modelArtifacts
                    .filter { it.mediaType?.startsWith("image/", ignoreCase = true) == true }
                    .map { "artifact://${it.id}" }
                    .distinct()
                    .take(8)
                if (imageRefs.isNotEmpty()) {
                    put("_nexo_image_refs", JSONArray(imageRefs))
                }
            }
        )
        onEvent(
            AgentEvent.AssistantReceived(
                round = round,
                contentChars = if (presentReply) assistantMessage.optString("content").length else 0,
                reasoningContent = assistantReasoning,
                toolNames = toolCalls.map { it.name },
                artifacts = modelArtifacts,
            )
        )
    }

    private fun appendToolReceipt(outcome: ToolOutcome) {
        runController.dataBoundary.recordResult(outcome.call.name, outcome.result)
        val receipt = runController.workflowPolicy?.takeIf { purpose.allowsTools }?.receiptLabel(outcome.call.id)
        val result = receipt?.let { receiptId ->
            val content = runCatching { JSONObject(outcome.result.content) }.getOrNull()
                ?.put("nexo_receipt", receiptId)?.toString()
                ?: (outcome.result.content + "\n[Nexo 工具回执: $receiptId]")
            outcome.result.copy(content = content)
        } ?: outcome.result
        val wrapped = if (result.sensitive) result else {
            val transformed = io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
                .transformToolResult(outcome.call.name, result.content, promptInjection)
            if (transformed == result.content) result else result.copy(content = transformed)
        }
        appendMessage(AgentConversationCodec.toolResultMessage(outcome.call, wrapped))
    }

    /** Roll back or cleanly close an in-flight tool batch before unwinding for approval suspension. */
    private fun sanitizeSuspendedToolBatch(
        reply: AgentTurnDriver.Reply<TurnBody, AgentModelClient.ToolCall>,
        completedReceipts: List<ToolOutcome>,
    ) {
        if (completedReceipts.isEmpty()) {
            val expectedId = "assistant-$operationId-${reply.round}"
            if (messages.length() > 0) {
                val tail = messages.optJSONObject(messages.length() - 1)
                if (tail?.optString("role") == "assistant" && tail.optString("_nexo_message_id") == expectedId) {
                    messages.remove(messages.length() - 1)
                }
            }
            if (transcript.length() > 0) {
                val tail = transcript.optJSONObject(transcript.length() - 1)
                if (tail?.optString("role") == "assistant" && tail.optString("_nexo_message_id") == expectedId) {
                    transcript.remove(transcript.length() - 1)
                }
            }
            publishedTranscriptSize = -1
            publishTranscript()
            return
        }
        val completedIds = completedReceipts.mapTo(mutableSetOf()) { it.call.id }
        reply.calls.filterNot { it.id in completedIds }.forEach { pending ->
            val placeholder = AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "APPROVAL_SUSPENDED_PENDING_RETRY")
                    .put("tool", pending.name)
                    .put("message", "该工具调用因等待审批挂起而尚未执行；审批通过恢复后请重新调用以继续。")
                    .toString(),
                sensitive = AgentSensitiveToolPolicy.isSensitive(pending.name),
            )
            appendMessage(AgentConversationCodec.toolResultMessage(pending, placeholder))
        }
        publishTranscript()
    }

    /** General loop detector for consecutive identical tool calls returning identical results. */
    private fun checkRepetitiveToolBatch(receipts: List<ToolOutcome>) {
        if (receipts.isEmpty() || receipts.all { fileCheck(it) != null }) {
            previousToolBatchSignature = emptyList()
            repeatedToolBatchCount = 0
            return
        }
        val signature = receipts.map { (call, result) ->
            val argsDigest = io.github.mangi.nexo.agent.capability.A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
            val resultDigest = io.github.mangi.nexo.agent.capability.A2AToolCallIdentity.canonicalArgumentsDigest(
                JSONObject().put("content", result.content.take(4_096)),
            )
            "${call.name}|$argsDigest|$resultDigest"
        }
        if (signature == previousToolBatchSignature) {
            repeatedToolBatchCount++
        } else {
            previousToolBatchSignature = signature
            repeatedToolBatchCount = 1
        }
        when (repeatedToolBatchCount) {
            4 -> appendWorkflowInstruction(
                "已连续多次重复执行完全相同的工具调用且返回结果无变化，请勿继续重复相同调用；请改用其他方法或基于已有结果直接回复用户。",
            )
            6 -> {
                runController.throwIfStopped()
                if (purpose.acceptsSteering && appendPendingSteeringMessage()) {
                    previousToolBatchSignature = emptyList()
                    repeatedToolBatchCount = 0
                } else {
                    throw AgentModelFailure(
                        "TOOL_CALL_LOOP_DETECTED",
                        false,
                        "检测到连续重复执行相同的工具调用且无进展，已停止循环并保留已有工具回执。",
                    )
                }
            }
        }
    }

    /** Only settled stat_file receipts without an error can prove unchanged file work. */
    private fun fileCheck(outcome: ToolOutcome): RunTurnContinuation.FileCheck? {
        val (call, result) = outcome
        if (call.name != "stat_file") return null
        val receipt = runCatching { JSONObject(result.content) }.getOrNull() ?: return null
        if (receipt.opt("ok") != true) return null
        val file = receipt.optJSONObject("file") ?: return null
        val path = file.optString("path")
        val revision = file.optString("revision")
        val arguments = io.github.mangi.nexo.agent.capability.A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
        if (path.isBlank() || revision.isBlank() || arguments.isBlank()) return null
        return RunTurnContinuation.FileCheck(arguments, path, revision)
    }

    private fun hasTransientAssistantPrefill(): Boolean =
        (0 until messages.length()).any { index ->
            messages.optJSONObject(index)?.let(io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks::isTransientPrefill) == true
        }

    private fun stripTransientAssistantPrefill() {
        for (index in messages.length() - 1 downTo 0) {
            val item = messages.optJSONObject(index) ?: continue
            if (io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks.isTransientPrefill(item)) {
                messages.remove(index)
            }
        }
    }

    private fun appendWorkflowInstruction(instruction: String) {
        stripTransientAssistantPrefill()
        // Control input stays out of the user transcript and does not renew the run budget.
        messages.put(JSONObject().put("role", "user").put("content", "[Nexo 运行器提示，不是用户消息] $instruction")
            .put(io.github.mangi.nexo.agent.prompt.PROMPT_INJECTION_MARKER, true))
    }

    private fun ProviderEvent.isReplyContent(): Boolean = when (this) {
        is ProviderEvent.BlockStart -> kind == AssistantBlockKind.TEXT
        is ProviderEvent.BlockDelta -> kind == AssistantBlockKind.TEXT
        is ProviderEvent.BlockEnd -> kind == AssistantBlockKind.TEXT
        is ProviderEvent.SearchSuggestions -> true
        else -> false
    }

    private fun appendPendingSteeringMessage(): Boolean {
        var supplement = runController.pollSteeringMessage() ?: return false
        stripTransientAssistantPrefill()
        previousToolBatchSignature = emptyList()
        repeatedToolBatchCount = 0
        while (true) {
            appendMessage(steeringMessage(supplement))
            context.userAppended()
            supplement = runController.pollSteeringMessage() ?: break
        }
        return true
    }

    private fun appendPendingSteeringOrSeal(): Boolean {
        val supplement = runController.pollSteeringOrSeal() ?: return false
        stripTransientAssistantPrefill()
        previousToolBatchSignature = emptyList()
        repeatedToolBatchCount = 0
        appendMessage(steeringMessage(supplement))
        context.userAppended()
        return true
    }

    private fun steeringPrompt(supplement: String): String =
        "用户补充指令：$supplement\n\n请基于当前任务上下文继续执行，不要从头重复已经完成或已经验证过的操作。"

    private fun steeringMessage(supplement: AgentRunController.SteeringMessage): JSONObject =
        AgentConversationCodec.userTextMessage(steeringPrompt(supplement.text))
            .put("_nexo_message_id", "user-$operationId-supplement-${++supplementIndex}")
            .also { AgentConversationCodec.writePluginSources(it, supplement.sourcePluginIds, supplement.sourcePluginRequestIds) }

    private suspend fun executeToolBatch(
        round: Int,
        toolCalls: List<AgentModelClient.ToolCall>,
        stopReason: AssistantStopReason,
        onOutcome: suspend (ToolOutcome) -> Unit,
    ): List<ToolOutcome> = ToolBatchDispatch.execute(
        calls = toolCalls,
        acceptsToolCalls = stopReason == AssistantStopReason.TOOL_USE,
        nameOf = AgentModelClient.ToolCall::name,
        decisionTool = UserDecisionBarrier.TOOL_NAME,
        subagentTool = AgentSubagentToolCatalog.TOOL_NAME,
        steeringPending = ::steeringPending,
        isAvailable = { it in availableToolNames },
        slotOf = toolBatchSlot,
        rejectInvalidStop = { call ->
            when (stopReason) {
                AssistantStopReason.OUTPUT_LIMIT -> rejectedToolOutcome(
                    round, call, "TRUNCATED_TOOL_CALL",
                    "模型输出达到长度上限，工具参数可能不完整；本次调用未执行，请重新提交完整参数。",
                )
                else -> rejectedToolOutcome(
                    round, call, "UNEXPECTED_TOOL_CALL",
                    "模型在 ${stopReason.name} 终止状态下返回了工具调用；本批调用未执行，请重新规划。",
                )
            }.also { onOutcome(it) }
        },
        deferForDecision = { call ->
            val result = JSONObject().put("ok", false).put("code", "INPUT_DECISION_REQUIRED")
                .put("status", "not_executed")
                .put("message", "本轮须先取得用户决定；收到答案后再决定是否调用。")
            val sensitive = AgentSensitiveToolPolicy.isSensitive(call.name)
            if (sensitive) sensitiveToolCallIds += call.id
            ToolOutcome(call.copy(round = round), AgentModelClient.ToolResult(result.toString(), sensitive = sensitive)).also { onOutcome(it) }
        },
        deferForSteering = { call ->
            val roundCall = call.copy(round = round)
            val result = deferredForSteering(roundCall)
            if (result.sensitive) sensitiveToolCallIds += roundCall.id
            ToolOutcome(roundCall, result).also { onOutcome(it) }
        },
        executeOne = { executeTool(round, it.copy(round = round), onOutcome) },
        executeSubagents = { batch -> executeParallelSubagents(round, batch.map { it.copy(round = round) }, onOutcome) },
        executeReaders = { batch -> executeParallelReadTools(round, batch.map { it.copy(round = round) }, onOutcome) },
    )

    private suspend fun executeParallelSubagents(
        round: Int,
        calls: List<AgentModelClient.ToolCall>,
        onOutcome: suspend (ToolOutcome) -> Unit,
    ): List<ToolOutcome> {
        runController.awaitIfPaused()
        budgetGuard.reserveToolCalls(calls.size)
        if (calls.isNotEmpty()) modelRound.localEffectStarted()
        calls.forEach { emitParallelToolStarted(round, it) }
        val gate = RunSubagentGate(maxParallelAgents)
        val outcomes = ParallelToolBatch.execute(calls, { finishParallelTool(round, it) }, onOutcome) { call ->
            val result = try {
                gate.withPermit(
                    onQueued = { position ->
                        onEvent(AgentEvent.SubagentQueued(round, call.id, subagentType(call), gate.limit, position))
                    },
                    onAdmitted = { waitedMillis ->
                        onEvent(AgentEvent.SubagentAdmitted(round, call.id, subagentType(call), waitedMillis))
                    },
                ) { executeAdmittedSubagent(round, call) }
            } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
                throw suspended
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (runController.isCancelled) {
                    AgentModelClient.ToolResult(
                        JSONObject().put("ok", false).put("code", "SUBAGENT_CANCELLED").put("message", "已停止").toString(),
                    )
                } else {
                    failedToolResult(failure)
                }
            }
            ToolOutcome(call, result)
        }
        runController.awaitIfPaused()
        return outcomes
    }

    private suspend fun executeAdmittedSubagent(round: Int, call: AgentModelClient.ToolCall): AgentModelClient.ToolResult =
        SubagentConcurrencyGate.shared.withPermitSuspend(
            checkActive = runController::throwIfCancelled,
            onQueued = { position ->
                onEvent(AgentEvent.SubagentQueued(
                    round, call.id, subagentType(call), SubagentConcurrencyGate.DEFAULT_GLOBAL_LIMIT, position,
                ))
            },
            onAdmitted = { waitedMillis ->
                onEvent(AgentEvent.SubagentAdmitted(round, call.id, subagentType(call), waitedMillis))
            },
        ) { executeWithInvocation(call) }

    private suspend fun executeParallelReadTools(
        round: Int,
        calls: List<AgentModelClient.ToolCall>,
        onOutcome: suspend (ToolOutcome) -> Unit,
    ): List<ToolOutcome> {
        runController.awaitIfPaused()
        budgetGuard.reserveToolCalls(calls.size)
        calls.forEach { emitParallelToolStarted(round, it) }
        val outcomes = ParallelToolBatch.execute(calls, { finishParallelTool(round, it) }, onOutcome) { call ->
            val result = if (runController.isCancelled) {
                cancelledToolResult()
            } else {
                try {
                    executeWithInvocation(call)
                } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
                    throw suspended
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (runController.isCancelled) {
                        cancelledToolResult()
                    } else {
                        failedToolResult(failure)
                    }
                }
            }
            ToolOutcome(call, result)
        }
        runController.awaitIfPaused()
        return outcomes
    }

    private fun emitParallelToolStarted(round: Int, call: AgentModelClient.ToolCall) {
        synchronized(toolBatchLock) {
            onEvent(AgentEvent.ToolStarted(
                round = round,
                toolCallId = call.id,
                name = call.name,
                argsPreview = traceFormatter.summarizeArguments(call),
                command = traceFormatter.displayCommand(call),
            ))
        }
    }

    private fun finishParallelTool(round: Int, outcome: ToolOutcome) {
        synchronized(toolBatchLock) {
            val (call, result) = outcome
            if (result.sensitive || AgentSensitiveToolPolicy.isSensitive(call.name)) sensitiveToolCallIds += call.id
            if (!runController.isCancelled) emitToolFinished(round, call, result)
        }
    }

    private fun failedToolResult(failure: Exception): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            JSONObject().put("ok", false).put("code", "TOOL_ERROR")
                .put("message", failure.message ?: failure.javaClass.simpleName).toString(),
        )

    private fun cancelledToolResult(): AgentModelClient.ToolResult = AgentModelClient.ToolResult(
        content = JSONObject()
            .put("ok", false)
            .put("code", "TOOL_CANCELLED")
            .put("message", "已停止；该只读调用未执行")
            .toString(),
    )

    private suspend fun executeTool(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        onOutcome: suspend (ToolOutcome) -> Unit,
    ): ToolOutcome {
        runController.awaitIfPaused()
        if (toolCall.name !in availableToolNames) {
            return rejectedToolOutcome(
                round = round,
                toolCall = toolCall,
                code = "TOOL_NOT_AVAILABLE",
                message = "工具未在本轮能力目录中提供，请使用当前可用工具",
            ).also { onOutcome(it) }
        }
        val roundCall = if (toolCall.round == round) toolCall else toolCall.copy(round = round)
        budgetGuard.beforeToolCall()
        // Discovery only changes this run's catalogue. Unknown and effectful tools keep the
        // conservative recovery fence, even if the call later fails.
        if (roundCall.name !in NexoToolDiscoveryCatalog.NAMES &&
            NexoToolEffectClassifier.classify(roundCall.name) != io.github.zhh_lgtm.nexo.kernel.api.EffectClass.READ) {
            modelRound.localEffectStarted()
        }
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = roundCall.id,
                name = roundCall.name,
                argsPreview = traceFormatter.summarizeArguments(roundCall),
                command = traceFormatter.displayCommand(roundCall),
            )
        )

        val result = try {
            if (roundCall.name == AgentSubagentToolCatalog.TOOL_NAME) {
                executeAdmittedSubagent(round, roundCall)
            } else {
                executeWithInvocation(roundCall)
            }
        } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            throw suspended
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "TOOL_ERROR")
                    .put("message", throwable.message ?: throwable.javaClass.simpleName)
                    .toString(),
            )
        }
        if (result.sensitive || AgentSensitiveToolPolicy.isSensitive(roundCall.name)) {
            sensitiveToolCallIds += roundCall.id
        }

        val outcome = ToolOutcome(roundCall, result)
        if (roundCall.name == NexoToolDiscoveryCatalog.ACTIVATE) {
            runCatching { JSONObject(result.content) }.getOrNull()?.takeIf { it.optBoolean("ok") }?.let { json ->
                val newlyAvailable = linkedSetOf<String>()
                json.optString("tool_id").takeIf(String::isNotBlank)?.let(newlyAvailable::add)
                json.optJSONArray("activated_tools")?.let { arr ->
                    for (i in 0 until arr.length()) arr.optString(i).takeIf(String::isNotBlank)?.let(newlyAvailable::add)
                }
                if (newlyAvailable.isNotEmpty()) availableToolNames = availableToolNames + newlyAvailable
            }
        }
        try { emitToolFinished(round, roundCall, result) }
        finally { onOutcome(outcome) }
        return outcome
    }

    private fun subagentType(toolCall: AgentModelClient.ToolCall): String =
        runCatching { JSONObject(toolCall.argumentsJson).optString("subagent_type") }
            .getOrDefault("").ifBlank { "subagent" }

    private fun rejectedToolOutcome(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        code: String,
        message: String,
    ): ToolOutcome {
        onEvent(
            AgentEvent.ToolStarted(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                argsPreview = traceFormatter.summarizeArguments(toolCall),
                command = traceFormatter.displayCommand(toolCall),
            )
        )
        val result = AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
            sensitive = AgentSensitiveToolPolicy.isSensitive(toolCall.name),
        )
        if (result.sensitive) sensitiveToolCallIds += toolCall.id
        emitToolFinished(round, toolCall, result)
        return ToolOutcome(toolCall, result)
    }

    private fun emitToolFinished(
        round: Int,
        toolCall: AgentModelClient.ToolCall,
        result: AgentModelClient.ToolResult,
    ) {
        val artifact = if (toolCall.name in setOf("write_file", "edit_file", "copy_file", "move_file", "voice_synthesize", "deliver_file")) runCatching { JSONObject(result.content) }
            .getOrNull()?.takeIf { it.optBoolean("ok") && it.optString("artifact_id").matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")) }
            else null
        val artifacts = result.artifacts.ifEmpty { artifact?.let {
            listOf(io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference(it.getString("artifact_id"),
                it.optString("path").substringAfterLast('/').substringAfterLast('\\').take(255).ifBlank { "文件" },
                io.github.mangi.nexo.data.repository.NexoArtifactMedia.mimeType(it.optString("mime_type"), it.optString("path"))))
        }.orEmpty() }
        val workflow = if (toolCall.name in setOf("plan_manage", "goal_manage", "notepad_manage"))
            runCatching { JSONObject(result.content) }.getOrNull()?.takeIf { it.optBoolean("ok") }
                ?.optString("execution_reference")?.takeIf {
                    it.matches(Regex("nexo-workflow://[a-f0-9]{64}/(?:plan|goal|notepad)/[a-f0-9]{64}"))
                } else null
        val finished = AgentEvent.ToolFinished(
                round = round,
                toolCallId = toolCall.id,
                name = toolCall.name,
                resultSummary = traceFormatter.summarizeResult(toolCall.name, result),
                imageCount = result.images.size,
                imageBytes = result.images.sumOf { it.bytes },
                success = traceFormatter.isSuccessResult(result),
                effectUnknown = traceFormatter.isUnconfirmedResult(result),
                failureCode = traceFormatter.failureCode(result),
                command = result.command,
                artifactId = artifacts.firstOrNull()?.id,
                artifactName = artifacts.firstOrNull()?.name,
                artifacts = artifacts,
                workflowReference = workflow,
                verifiedGuiDisplay = traceFormatter.verifiedGuiDisplay(toolCall.name, result),
                confirmedForSkill = io.github.mangi.nexo.agent.skill.SkillRunQuality.confirmedResult(result),
                verifiedCsvTotals = toolCall.name == "read_file" && result.content.length <= 32_768 &&
                    runCatching { JSONObject(toolCall.argumentsJson).optJSONObject("csv_summary") != null &&
                        AgentFileResultFormatter.balancedCsvSummary(JSONObject(result.content)) }.getOrDefault(false),
            )
        onEvent(finished)
        runController.workflowPolicy?.takeIf { policy ->
            runController.executionIdentity?.runId?.value.let { it == null || it == policy.runId }
        }
            ?.observe(finished, toolCall.argumentsJson, verifiedResult = result.artifacts.isNotEmpty() ||
                runCatching { JSONObject(result.content).let { json ->
                    json.optBoolean("ok", false) && !json.optBoolean("running") &&
                        (!json.has("exit_code") || json.optInt("exit_code", -1) == 0) &&
                        json.optString("status") !in setOf("pending", "queued", "submitted", "waiting", "running")
                } }.getOrDefault(false))
    }

    private fun appendToolImages(
        round: Int,
        outcomes: List<ToolOutcome>,
    ) {
        // 每个已完成结果立即落盘；图片观察仍统一放在完整工具批次之后。
        val imageOutcomes = outcomes.filter { outcome -> outcome.result.images.isNotEmpty() }
        if (imageOutcomes.isEmpty()) {
            return
        }

        // 工具截图是瞬时观察，不是会话资产。下一次思考消费后立即删除。
        discardPendingToolImageMessage()
        val images = imageOutcomes.flatMap { outcome -> outcome.result.images }
        val toolNames = imageOutcomes
            .map { outcome -> outcome.call.name }
            .distinct()
            .joinToString(", ")
        pendingToolImageMessage = AgentConversationCodec.userMessage(
            text = "Latest observation image(s) returned by tool(s): $toolNames.",
            images = images,
        ).put("_nexo_observation", true).also(messages::put)

        imageOutcomes.forEach { outcome ->
            onEvent(
                AgentEvent.ToolImagesAttached(
                    round = round,
                    toolName = outcome.call.name,
                    imageCount = outcome.result.images.size,
                    imageBytes = outcome.result.images.sumOf { it.bytes },
                )
            )
        }
    }

    private fun discardPendingToolImageMessage() {
        val pending = pendingToolImageMessage ?: return
        pendingToolImageMessage = null
        for (index in messages.length() - 1 downTo 0) {
            if (messages.optJSONObject(index) === pending) {
                messages.remove(index)
                return
            }
        }
    }

    private fun ProviderEvent.toAgentEvent(round: Int): AgentEvent? =
        when (this) {
            ProviderEvent.RequestStarted -> AgentEvent.ProviderRequestStarted(round)
            is ProviderEvent.ResponseHeaders -> AgentEvent.ProviderResponseStarted(
                round = round,
                httpCode = httpCode,
                upstreamProvider = upstreamProvider,
                upstreamAccount = upstreamAccount,
                upstreamModel = upstreamModel,
                routeFallback = routeFallback,
            )
            is ProviderEvent.BlockStart -> AgentEvent.AssistantBlockStart(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
            )
            is ProviderEvent.BlockDelta -> AgentEvent.AssistantBlockDelta(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                deltaChars = delta.length,
                delta = delta,
            )
            is ProviderEvent.BlockEnd -> AgentEvent.AssistantBlockEnd(
                round = round,
                kind = kind.toRuntimeKind(),
                index = index,
                blockId = blockId,
                name = name,
                contentChars = content.length,
                replacementContent = content.takeIf { replaceContent },
            )
            is ProviderEvent.Usage -> AgentEvent.UsageReceived(round = round, usage = usage)
            is ProviderEvent.HostedToolStarted -> AgentEvent.HostedToolStarted(
                round = round,
                toolCallId = id,
                name = name,
            )
            is ProviderEvent.HostedToolFinished -> AgentEvent.HostedToolFinished(
                round = round,
                toolCallId = id,
                name = name,
                success = success,
            )
            is ProviderEvent.SearchSuggestions -> AgentEvent.SearchSuggestions(round, index, html)
            is ProviderEvent.Completed -> null
        }

    private fun AssistantBlockKind.toRuntimeKind(): AgentEvent.AssistantBlockKind =
        when (this) {
            AssistantBlockKind.TEXT -> AgentEvent.AssistantBlockKind.TEXT
            AssistantBlockKind.THINKING -> AgentEvent.AssistantBlockKind.THINKING
            AssistantBlockKind.TOOL_CALL -> AgentEvent.AssistantBlockKind.TOOL_CALL
        }

}
