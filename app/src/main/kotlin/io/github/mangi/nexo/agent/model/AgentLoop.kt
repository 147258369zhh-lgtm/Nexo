package io.github.mangi.nexo.agent.model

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
import io.github.zhh_lgtm.nexo.run.RunToolExecution
import io.github.zhh_lgtm.nexo.run.RunModelRound
import io.github.zhh_lgtm.nexo.run.RunTurnContinuation
import io.github.zhh_lgtm.nexo.run.ToolBatchDispatch
import io.github.zhh_lgtm.nexo.run.ToolBatchSlot
import io.github.zhh_lgtm.nexo.run.ToolBatchProgressTracker
import org.json.JSONArray
import org.json.JSONObject

/**
 * 单次 Agent run 的纯编排循环。
 *
 * 一次 assistant 响应及其完整工具批次构成一个 turn；
 * steering 在 turn 结束后注入；Run 预算控制每次模型请求、工具批次与总时长。
 */
internal class AgentLoop(
    private val config: ModelConfig,
    private val messages: JSONArray,
    private val tools: JSONArray,
    private val provider: AgentProviderClient,
    private val toolExecutor: AgentToolProtocol.ToolExecutor,
    private val runController: AgentRunController,
    private val traceFormatter: AgentToolTraceFormatter,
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
    private val onTranscript: (List<ConversationMessage>) -> Unit = {},
    private val purpose: ProviderRequestPurpose = ProviderRequestPurpose.CHAT,
    private val roleplayContext: RoleplayRunContext? = null,
    initialSupplementIndex: Int = 0,
    private val initialRound: Int = 1,
    private val metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
    private val budgetGuard: AgentRunBudgetGuard = AgentRunBudgetGuard(AgentRunBudgets.default(), initialRound),
    private val maxParallelAgents: Int = io.github.mangi.nexo.data.model.SubagentSettings.DEFAULT_MAX_PARALLEL_AGENTS,
    /** 本地 ToolDescriptor 决定的批次并发槽位；默认全部串行，未知工具不会被动并行。 */
    private val toolBatchSlot: (String) -> ToolBatchSlot = { ToolBatchSlot.SERIAL },
    private val compactionConfig: ModelConfig? = config,
    private val compactionProvider: AgentProviderClient = provider,
    private val captureModelMedia: (Int, List<AgentToolProtocol.ToolFile>) -> List<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference> = { _, _ -> emptyList() },
    private val currentSystemCount: () -> Int = { systemCount },
    private val promptInjection: io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection = io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection(),
    private val localChatSelection: ((JSONArray, String) -> JSONArray)? = null,
) {
    data class Result(
        val content: String,
        val reasoningContent: String,
        val sensitiveToolCallIds: Set<String>,
    )

    private data class ToolOutcome(
        val call: AgentToolProtocol.ToolCall,
        val result: AgentToolProtocol.ToolResult,
    )

    private var availableToolNames = emptySet<String>()
    private val accumulatedReasoning = StringBuilder()
    private val sensitiveToolCallIds = linkedSetOf<String>()
    private val toolBatchLock = Any()
    private var pendingToolImageMessage: JSONObject? = null
    private val modelRound = RunModelRound()
    private val context = createAgentContextSession(
        config, messages, systemCount, operationId, provider, runController,
        { sensitiveToolCallIds }, onEvent, onContextSnapshot, { transcript.length() },
        roleplay = roleplayContext != null,
        metricsScope = metricsScope,
        compactionConfig = compactionConfig, compactionProvider = compactionProvider,
        currentSystemCount = currentSystemCount, compactionHookText = promptInjection.compactionHookText,
    )
    private var supplementIndex = initialSupplementIndex
    private val toolProgress = ToolBatchProgressTracker()

    init {
        runController.dataBoundary.recordHistory(messages)
    }

    /** Capture the submitted assistant call before entering a potentially blocking input tool. */
    private suspend fun executeWithInvocation(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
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

    suspend fun run(): Result {
        val workflow = runController.workflowPolicy?.takeIf { policy ->
            purpose.allowsTools && runController.executionIdentity?.runId?.value.let { it == null || it == policy.runId }
        }
        return AgentTurnDriver.run(
            initialRound = initialRound,
            acceptsSteering = purpose.acceptsSteering,
            trackFileChecks = purpose == ProviderRequestPurpose.CHAT && (workflow == null || workflow.mode == RunMode.CHAT),
            host = object : AgentTurnDriver.Host<ModelTurn.Reply, AgentToolProtocol.ToolCall, ToolOutcome, Result> {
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
                private var candidateReply: String? = null
                override suspend fun advanceWorkflow(): Boolean {
                    val policy = workflow ?: return false
                    val instruction = policy.afterReply(candidateReply.orEmpty())
                    candidateReply = null
                    if (instruction == null) return false
                    appendWorkflowInstruction(instruction)
                    return true
                }

                override suspend fun requestModel(round: Int) = requestTurn(round, precedingTools, workflow).also {
                    precedingTools = it.body.tools
                }

                override suspend fun publishAssistant(reply: AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall>) {
                    acceptAssistant(reply)
                    candidateReply = if (reply.calls.isEmpty()) reply.body.response.assistantMessage.optString("content") else null
                }

                override suspend fun publishTranscript() = this@AgentLoop.publishTranscript()

                override suspend fun executeTools(
                    reply: AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall>,
                    onReceipt: suspend (ToolOutcome) -> Unit,
                ) = executeToolBatch(reply.round, reply.calls, reply.body.response.stopReason, onReceipt)

                override fun callId(call: AgentToolProtocol.ToolCall) = call.id
                override fun receiptCallId(receipt: ToolOutcome) = receipt.call.id
                override suspend fun rollbackAssistant(reply: AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall>) =
                    removeUnsettledAssistant(reply.round)
                override suspend fun recordPending(call: AgentToolProtocol.ToolCall) = appendPendingReceipt(call)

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

                override fun terminalContent(reply: AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall>): String {
                    val hadPrefill = hasTransientAssistantPrefill(messages)
                    stripTransientAssistantPrefill(messages)
                    val message = reply.body.response.assistantMessage
                    val rawContent = message.optString("content").trim()
                    val processed = io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
                        .postProcessAssistantReply(rawContent, reply.round, hadPrefill, promptInjection).trim()
                    val content = workflow?.coordinator?.finalNote?.takeIf(String::isNotBlank)?.let { note ->
                        if (processed.isBlank()) note else "$processed\n\n$note"
                    } ?: processed
                    if (content != rawContent && content.isNotBlank()) {
                        message.put("content", content)
                        for (i in messages.length() - 1 downTo 0) {
                            val item = messages.optJSONObject(i) ?: continue
                            if (item.optString("role") == "assistant") {
                                item.put("content", content)
                                break
                            }
                        }
                    }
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

                override suspend fun finish(reply: AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall>, content: String): Result {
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
    ): AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall> {
        val workflowRound = workflow?.beginModelRound()
        val presentReply = workflowRound?.presentReply != false
        val turn = ModelTurn(
            messages, config, sessionId, purpose, promptInjection, accumulatedReasoning,
            presentReply = presentReply,
            hostedRead = workflowRound?.hostedRead != false,
            onDeviceOnly = runController.isOnDeviceOnly,
            initialTools = tools,
            precedingTools = precedingTools,
            refreshTools = { visibleTools(workflow) },
            filterPublished = { io.github.mangi.nexo.agent.runtime.OnDeviceToolBoundary.filterPublished(it, runController) },
            localChatSelection = localChatSelection.takeIf { workflow == null || workflow.mode == RunMode.CHAT },
        )
        availableToolNames = turn.toolNames
        publishTranscript()
        val reply = turn.complete(
            endpoint = provider.capabilities.endpoint,
            compact = { context.compact(tools = it) },
            throwIfCancelled = runController::throwIfCancelled,
            captureModelMedia = { round, files -> captureModelMedia(round, files.toToolFiles()) },
        ) {
            val completion = modelRound.complete(
                initialRound = initialRound,
                allowsContextRecovery = purpose.allowsTools,
                prepare = {
                    turn.prepare(initialRound) { source, compose ->
                        roleplayContext?.projectMessages(source, compose = compose) ?: source
                    }
                },
                attempt = { round, request, observations -> requestAttempt(turn, round, request, observations) },
                isContextOverflow = { AgentModelFailure.transport(it)?.code == "CONTEXT_OVERFLOW" },
                discardAttemptReasoning = turn::discardAttemptReasoning,
                compact = { context.compact(force = true, tools = turn.tools) },
                discardTransientObservation = ::discardPendingToolImageMessage,
            )
            context.observeInputTokens(completion.inputTokens)
            completion.response
        }
        return AgentTurnDriver.Reply(reply.round, presentReply, reply, reply.calls)
    }

    private fun visibleTools(workflow: WorkflowRunPolicy?): JSONArray {
        val candidates = toolsForRound?.invoke() ?: tools
        if (workflow == null) return candidates
        return JSONArray().also { visible ->
            for (index in 0 until candidates.length()) {
                val schema = candidates.optJSONObject(index) ?: continue
                val name = schema.optJSONObject("function")?.optString("name") ?: continue
                // Discovery does not grant or run the underlying tool.
                if (name in NexoToolDiscoveryCatalog.NAMES || workflow.visible(name, NexoToolEffectClassifier.classify(name))) {
                    visible.put(schema)
                }
            }
        }
    }

    private suspend fun requestAttempt(
        turn: ModelTurn,
        round: Int,
        request: ProviderRequest,
        observations: RunModelRound.Observations,
    ): ModelRequestRetry.Result = modelRetry.complete(
        initialRound = round,
        request = request,
        provider = provider,
        controller = runController,
        onEvent = { event ->
            if (event is AgentEvent.RoundStarted) {
                budgetGuard.checkRound(event.round)
                observations.attemptStarted()
            }
            onEvent(event)
        },
        onProviderEvent = { attemptRound, event ->
            val publish = turn.observe(
                event,
                outputStarted = observations::modelOutputStarted,
                hostedStarted = {
                    observations.hostedToolStarted()
                    budgetGuard.beforeHostedToolCall()
                },
                hostedResult = runController.dataBoundary::recordHostedResult,
                inputTokens = observations::observeInputTokens,
            )
            if (publish) event.toAgentEvent(attemptRound)?.let(onEvent)
        },
        discardAttemptReasoning = turn::discardAttemptReasoning,
    ).also { ModelReplyValidation.checkResponse(purpose, it.response) }

    private fun acceptAssistant(reply: AgentTurnDriver.Reply<ModelTurn.Reply, AgentToolProtocol.ToolCall>) {
        val round = reply.round
        val presentReply = reply.present
        val toolCalls = reply.calls
        val assistantMessage = reply.body.response.assistantMessage
        val assistantReasoning = reply.body.reasoning
        val modelArtifacts = reply.body.artifacts
        // Strip transient assistant prefill before recording the real assistant turn so
        // multi-round tool loops never send adjacent assistant(prefill) + assistant(tool_calls).
        val hadPrefill = hasTransientAssistantPrefill(messages)
        stripTransientAssistantPrefill(messages)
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
        val result = outcome.result
        val wrapped = if (result.sensitive) result else {
            val transformed = io.github.mangi.nexo.agent.prompt.PromptRuntimeHooks
                .transformToolResult(outcome.call.name, result.content, promptInjection)
            if (transformed == result.content) result else result.copy(content = transformed)
        }
        appendMessage(AgentConversationCodec.toolResultMessage(outcome.call, wrapped))
    }

    private fun removeUnsettledAssistant(round: Int) {
        val expectedId = "assistant-$operationId-$round"
        for (history in listOf(messages, transcript)) {
            val tail = history.optJSONObject(history.length() - 1)
            if (tail?.optString("role") == "assistant" && tail.optString("_nexo_message_id") == expectedId) {
                history.remove(history.length() - 1)
            }
        }
        publishedTranscriptSize = -1
    }

    private fun appendPendingReceipt(pending: AgentToolProtocol.ToolCall) {
        val placeholder = AgentToolProtocol.ToolResult(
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

    /** General loop detector for consecutive identical tool calls returning identical results. */
    private fun checkRepetitiveToolBatch(receipts: List<ToolOutcome>) {
        val progress = toolProgress.afterBatch(
            receipts,
            fileCheck = { fileCheck(it) != null },
            name = { it.call.name },
            argumentsDigest = { io.github.mangi.nexo.agent.capability.A2AToolCallIdentity.canonicalArgumentsDigest(it.call.argumentsJson) },
            content = { it.result.content },
        )
        when (progress) {
            RunTurnContinuation.ToolBatchProgress.CONTINUE -> Unit
            RunTurnContinuation.ToolBatchProgress.GUIDE -> appendWorkflowInstruction(
                "已连续多次重复执行完全相同的工具调用且返回结果无变化，请勿继续重复相同调用；请改用其他方法或基于已有结果直接回复用户。",
            )
            RunTurnContinuation.ToolBatchProgress.STOP -> {
                runController.throwIfStopped()
                if (!purpose.acceptsSteering || !appendPendingSteeringMessage()) {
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
    private fun fileCheck(outcome: ToolOutcome): RunTurnContinuation.FileCheck? =
        ModelFileProgressEvidence.fromToolResult(outcome.call, outcome.result)?.let { evidence ->
            RunTurnContinuation.FileCheck(evidence.argumentsDigest, evidence.path, evidence.revision)
        }

    private fun appendWorkflowInstruction(instruction: String) {
        stripTransientAssistantPrefill(messages)
        // Control input stays out of the user transcript and does not renew the run budget.
        messages.put(ModelRunControlMessageBuilder.workflowInstruction(instruction))
    }

    private fun appendPendingSteeringMessage(): Boolean {
        var supplement = runController.pollSteeringMessage() ?: return false
        stripTransientAssistantPrefill(messages)
        toolProgress.reset()
        while (true) {
            runController.workflowPolicy?.onSteering(supplement.text)
            appendMessage(steeringMessage(supplement))
            context.userAppended()
            supplement = runController.pollSteeringMessage() ?: break
        }
        return true
    }

    private fun appendPendingSteeringOrSeal(): Boolean {
        val supplement = runController.pollSteeringOrSeal() ?: return false
        stripTransientAssistantPrefill(messages)
        toolProgress.reset()
        runController.workflowPolicy?.onSteering(supplement.text)
        appendMessage(steeringMessage(supplement))
        context.userAppended()
        return true
    }

    private fun steeringMessage(supplement: AgentRunController.SteeringMessage): JSONObject =
        ModelRunControlMessageBuilder.steeringMessage(
            operationId = operationId,
            index = ++supplementIndex,
            input = ModelRunControlMessageBuilder.SteeringInput(
                supplement.text,
                supplement.sourcePluginIds,
                supplement.sourcePluginRequestIds,
            ),
        )

    private suspend fun executeToolBatch(
        round: Int,
        toolCalls: List<AgentToolProtocol.ToolCall>,
        stopReason: AssistantStopReason,
        onOutcome: suspend (ToolOutcome) -> Unit,
    ): List<ToolOutcome> = ToolBatchDispatch.execute(
        calls = toolCalls.map { if (it.round == round) it else it.copy(round = round) },
        acceptsToolCalls = stopReason == AssistantStopReason.TOOL_USE,
        nameOf = AgentToolProtocol.ToolCall::name,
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
            ToolOutcome(call, AgentToolProtocol.ToolResult(result.toString(), sensitive = sensitive)).also { onOutcome(it) }
        },
        deferForSteering = { call ->
            val roundCall = call
            val result = deferredForSteering(roundCall)
            if (result.sensitive) sensitiveToolCallIds += roundCall.id
            ToolOutcome(roundCall, result).also { onOutcome(it) }
        },
        executeOne = { executeTool(round, it, onOutcome) },
        executeSubagents = { execution.executeParallel(it, subagents = true, onOutcome) },
        executeReaders = { execution.executeParallel(it, subagents = false, onOutcome) },
    )

    private val execution = RunToolExecution(
        budgetGuard, modelRound, maxParallelAgents,
        object : RunToolExecution.Host<AgentToolProtocol.ToolCall, ToolOutcome> {
            override suspend fun awaitIfPaused() = runController.awaitIfPaused()
            override fun checkActive() = runController.throwIfCancelled()
            override val cancelled get() = runController.isCancelled

            override fun started(call: AgentToolProtocol.ToolCall) = emitParallelToolStarted(call.round, call)
            override fun finished(receipt: ToolOutcome) = finishParallelTool(receipt.call.round, receipt)

            override fun queued(call: AgentToolProtocol.ToolCall, limit: Int, position: Int) {
                onEvent(AgentEvent.SubagentQueued(call.round, call.id, subagentType(call), limit, position))
            }

            override fun admitted(call: AgentToolProtocol.ToolCall, waitedMillis: Long) {
                onEvent(AgentEvent.SubagentAdmitted(call.round, call.id, subagentType(call), waitedMillis))
            }

            override suspend fun invoke(call: AgentToolProtocol.ToolCall) = ToolOutcome(call, executeWithInvocation(call))
            override fun failed(call: AgentToolProtocol.ToolCall, failure: Exception) =
                ToolOutcome(call, failedToolResult(failure))

            override fun cancelled(call: AgentToolProtocol.ToolCall, subagent: Boolean): ToolOutcome {
                val result = if (subagent) {
                    AgentToolProtocol.ToolResult(
                        JSONObject().put("ok", false).put("code", "SUBAGENT_CANCELLED").put("message", "已停止").toString(),
                    )
                } else cancelledToolResult()
                return ToolOutcome(call, result)
            }
        },
    )

    private fun emitParallelToolStarted(round: Int, call: AgentToolProtocol.ToolCall) {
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

    private suspend fun executeTool(
        round: Int,
        toolCall: AgentToolProtocol.ToolCall,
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
        val roundCall = toolCall
        budgetGuard.beforeToolCall()
        // Discovery only changes this run's catalogue. Use ToolEffectResolver so misclassified
        // read tools and verified read-only sub-actions do not falsely trip the recovery fence.
        if (roundCall.name !in NexoToolDiscoveryCatalog.NAMES) {
            val callArgs = runCatching { JSONObject(roundCall.argumentsJson.ifBlank { "{}" }) }.getOrElse { JSONObject() }
            val resolved = io.github.mangi.nexo.agent.capability.ToolEffectResolver.resolveEffectiveClass(
                toolId = roundCall.name,
                arguments = callArgs,
                descriptor = io.github.mangi.nexo.agent.capability.NexoToolDescriptors.describe(roundCall.name),
                allowFixedTerminalRead = true,
            )
            if (resolved != io.github.zhh_lgtm.nexo.kernel.api.EffectClass.READ) {
                modelRound.localEffectStarted()
            }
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
                execution.executeChild(roundCall).result
            } else {
                executeWithInvocation(roundCall)
            }
        } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            throw suspended
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (throwable: Exception) {
            runController.throwIfCancelled()
            AgentToolProtocol.ToolResult(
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
        // Discovery is not a permission grant. Only the next published tool set can admit the tool.
        try { emitToolFinished(round, roundCall, result) }
        finally { onOutcome(outcome) }
        return outcome
    }

    private fun rejectedToolOutcome(
        round: Int,
        toolCall: AgentToolProtocol.ToolCall,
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
        val result = ModelToolRejection.result(toolCall, code, message)
        if (result.sensitive) sensitiveToolCallIds += toolCall.id
        emitToolFinished(round, toolCall, result)
        return ToolOutcome(toolCall, result)
    }

    private fun emitToolFinished(
        round: Int,
        toolCall: AgentToolProtocol.ToolCall,
        result: AgentToolProtocol.ToolResult,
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
                settingsAuditId = if (toolCall.name == "nexo_control") {
                    io.github.mangi.nexo.agent.control.NexoAppControlTool.settingsReceipt(toolCall.argumentsJson, result.content)
                } else null,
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
            ?.observe(finished, toolCall.argumentsJson, rawResult = result.content, verifiedResult = result.artifacts.isNotEmpty() ||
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

}
