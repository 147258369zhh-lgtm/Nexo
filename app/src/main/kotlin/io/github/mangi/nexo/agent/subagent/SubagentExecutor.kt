package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import io.github.mangi.nexo.agent.capability.NexoCapabilityPolicyAdapter
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import io.github.mangi.nexo.agent.model.AgentRunExtensions
import io.github.mangi.nexo.agent.model.AgentContextSnapshot
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.ProviderClientFactory
import io.github.mangi.nexo.agent.model.AgentModelExecutionException
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.NexoExecutionRecorder
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.intersect
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.AgentRuntimeLimitsStore
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 执行单次 `subagent` 工具调用：管理独立子上下文、过滤工具目录、实时镜像内部步骤，并向父 Agent 返回结构化摘要。
 */
internal class SubagentExecutor(
    private val conversationKey: String,
    private val parentController: AgentRunController,
    private val promptScope: PromptRunScope = PromptRunScope(),
    private val configProvider: suspend (
        profileName: String,
        explicitProviderId: String?,
        explicitModelId: String?,
        explicitReasoningEffort: ReasoningEffort?,
        estimatedInputTokens: Int,
    ) -> ResolvedSubagentConfig,
    private val capabilitiesProvider: () -> AgentToolCapabilities,
    private val baseToolExecutor: AgentToolProtocol.ToolExecutor,
    private val skillContext: SkillContext,
    private val memoryContext: AgentMemoryContext,
    private val memoryContextForTask: suspend (String, Int?) -> AgentMemoryContext = { _, _ -> memoryContext },
    private val mcpTools: JSONArray,
    private val executionContext: TerminalExecutionContext?,
    private val onProgress: (AgentEvent.SubagentProgress) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
    private val inheritedToolPolicy: io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy = io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy.UNRESTRICTED,
    private val currentToolPolicy: () -> io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy = { inheritedToolPolicy },
    private val capabilityDirectory: io.github.zhh_lgtm.nexo.application.api.CapabilityDirectory? = null,
    private val toolAvailable: (String) -> Boolean = { true },
    private val authorizeChildTool: suspend (AgentToolProtocol.ToolCall, AgentRunController) -> AgentToolProtocol.ToolResult? = { _, _ -> null },
    private val recordRejectedChildTool: (AgentToolProtocol.ToolCall, AgentRunController) -> Unit = { _, _ -> },
    private val childExecutionFactory: (String,String,RunBudget,AgentRunController) -> NexoExecutionRecorder? = { _,_,_,_ -> null },
    private val allowHighRiskTools: Boolean = true,
    private val providerFactory: (ModelConfig) -> AgentProviderClient = ProviderClientFactory::getClient,
    private val extensionsFactory: (AgentRunController, AgentToolProtocol.ToolExecutor, String) -> AgentRunExtensions = { _, _, _ -> AgentRunExtensions.NONE },
    private val registeredSchema: (String) -> JSONObject? = { null },
    private val fallbackConfigsProvider: suspend (ModelConfig) -> List<ModelConfig> = { emptyList() },
) {
    private val latestSnapshots = ConcurrentHashMap<String, String>()

    fun latestSnapshotJson(toolCallId: String): String? = latestSnapshots[toolCallId]

    suspend fun execute(
        parentRound: Int,
        toolCall: AgentToolProtocol.ToolCall,
    ): AgentToolProtocol.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent 参数必须是合法的 JSON 对象")

        val prompt = args.optString("prompt").trim()
        val description = args.optString("description").trim()
            .replace(Regex("\\s+"), " ")
            .take(120)
        if (prompt.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "prompt 不能为空")
        }
        if (description.isEmpty()) {
            return errorResult("INVALID_ARGUMENTS", "description 不能为空")
        }

        val explicitProviderId = args.optString("provider_id").trim()
            .takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
        val explicitModelId = args.optString("model_id").trim()
            .takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
        if (explicitProviderId != null && explicitProviderId.length > 128) {
            return errorResult("INVALID_ARGUMENTS", "provider_id 不能超过 128 个字符")
        }
        if (explicitModelId != null && explicitModelId.length > 256) {
            return errorResult("INVALID_ARGUMENTS", "model_id 不能超过 256 个字符")
        }
        val reasoningValue = args.optString("reasoning_effort").trim()
            .takeUnless { it.isEmpty() || it.equals("null", ignoreCase = true) }
        val explicitReasoningEffort = reasoningValue?.let { value ->
            ReasoningEffort.fromWireValue(value)
                ?: return errorResult(
                    "INVALID_ARGUMENTS",
                    "reasoning_effort 不是受支持的思考强度：$value",
                )
        }

        val resumeId = args.optString("resume").trim()
        val requestedType = args.optString("subagent_type").trim().lowercase()
        val isResume = resumeId.isNotEmpty()
        if (args.has("tools") && !args.isNull("tools") && args.optJSONArray("tools") == null) {
            return errorResult("INVALID_ARGUMENTS", "tools 必须是字符串数组")
        }
        val hasExplicitTools = args.has("tools") && !args.isNull("tools")
        val explicitTools = if (hasExplicitTools) args.getJSONArray("tools").toStringList() else emptyList()

        if (isResume && requestedType.isNotEmpty()) {
            return errorResult(
                "RESUME_WITH_TYPE_UNAVAILABLE",
                "resume 续接已有 Subagent 时不得同时指定 subagent_type；请仅传递 resume 与 prompt。",
            )
        }

        // Capture before config resolution or any suspension. Approval later in this run cannot
        // promote an already delegated research task into an executor.
        val readOnly = parentController.workflowPolicy?.requiresReadOnlySubagent() == true
        val entry: SubagentSessionStore.Entry
        if (isResume) {
            val existing = SubagentSessionStore.get(conversationKey, resumeId)
                ?: return errorResult(
                    "SUBAGENT_NOT_FOUND",
                    "未找到可续接的 Subagent：$resumeId（可能已过期或不属于当前会话）",
                )
            entry = SubagentSessionStore.resume(conversationKey, existing)
                ?: return errorResult(
                    "SUBAGENT_ALREADY_RUNNING",
                    "Subagent $resumeId 当前正在运行中，无法并发续接",
                )
        } else {
            val catalog = SubagentProfileCatalog.listAll()
            val customRole = args.optString("role").trim()
            val profile = SubagentProfile.resolve(
                name = requestedType,
                catalog = catalog,
                customRole = customRole,
                customTools = explicitTools.takeIf { hasExplicitTools },
            )
            entry = SubagentSessionStore.create(conversationKey, profile)
        }

        var controllerBinding: AgentRunController.ResourceBinding? = null
        return try {
            val childController = AgentRunController(instructionParent = parentController)
            controllerBinding = parentController.register {
                val failure = parentController.abortFailure
                if (failure == null) childController.cancel() else childController.abort(failure)
            }
            executeRegistered(
                entry, childController, parentRound, toolCall, prompt, description, isResume, readOnly,
                explicitProviderId, explicitModelId, explicitReasoningEffort,
                explicitTools.takeIf { isResume && hasExplicitTools },
            )
        } finally {
            // complete() also releases this exact attempt. A late finally cannot release a newer resume.
            SubagentSessionStore.releaseRunning(conversationKey, entry)
            controllerBinding?.close()
        }
    }

    private suspend fun executeRegistered(
        entry: SubagentSessionStore.Entry,
        childController: AgentRunController,
        parentRound: Int,
        toolCall: AgentToolProtocol.ToolCall,
        prompt: String,
        description: String,
        isResume: Boolean,
        readOnly: Boolean,
        explicitProviderId: String?,
        explicitModelId: String?,
        explicitReasoningEffort: ReasoningEffort?,
        requestedTools: List<String>?,
    ): AgentToolProtocol.ToolResult {
        val priorHistory = entry.history
        val baseProfile = entry.profile
        // The child's answer and tool activity go back to its parent, even when the child uses an embedded model.
        val replayHistory = if (parentController.isOnDeviceOnly) priorHistory
            else io.github.mangi.nexo.agent.model.ChatHistoryPrivacy.cloudHistory(priorHistory)
        val subagentId = entry.subagentId
        val resolved = runCatching {
            // 子 Agent 的请求由 prompt、续接历史与 Profile 系统提示组成；在选出模型前
            // 已可完整估算，因此与主聊天使用同一份输入预算。
            val estimatedInputTokens = ContextBudgetPolicy.estimateTextTokens(prompt) +
                ContextBudgetPolicy.estimateMessages(replayHistory) +
                ContextBudgetPolicy.estimateTextTokens(baseProfile.buildSystemPrompt())
            configProvider(
                baseProfile.name,
                // The raw Profile name is stable across resume and setting changes.
                explicitProviderId,
                explicitModelId,
                explicitReasoningEffort,
                estimatedInputTokens,
            )
        }.getOrElse { throwable ->
            if (throwable is kotlinx.coroutines.CancellationException || throwable is AgentRunCancelledException) {
                throw throwable
            }
            if (parentController.isCancelled) {
                parentController.throwIfCancelled()
            }
            return errorResult("SUBAGENT_CONFIG_ERROR", throwable.message ?: "无法加载 Subagent 模型配置")
        }
        val readOnlyToolsForSubagent = if (readOnly) {
            io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier.readOnlyToolIds() +
                listOf("browser_use", "nexo_control", "plugin", "automation_manage", "terminal_job", "terminal_daemon", "cloud_document", "cloud_media", "connector_call", "skills_inspect_github")
        } else null
        val profile = baseProfile.withRuntimeToolPolicy(
            toolsOverride = resolved.toolsOverride,
            additionalDisallowedTools = resolved.disallowedTools,
        ).withRequestedTools(requestedTools)
            .withRequestedTools(readOnlyToolsForSubagent)
        val resolvedConfig = resolved.config.let { cfg ->
            if (cfg.contextWindow != null) cfg
            else cfg.copy(contextWindow = AgentRuntimeLimitsStore.current().subagentDefaultContextTokens)
        }
        val modelLabel = resolvedConfig.modelDisplayName.ifBlank { resolvedConfig.model }
        val tracker = StepTracker(
            subagentId = subagentId,
            subagentType = profile.name,
            description = description,
            prompt = prompt,
            model = modelLabel,
            provider = resolvedConfig.providerName,
            modelSource = resolved.modelSource.wireValue,
            reasoningEffort = resolvedConfig.effectiveReasoningEffort.wireValue,
            reasoningSource = resolved.reasoningSource.wireValue,
            toolsSummary = profile.toolHighlights.joinToString(", "),
            maxToolCalls = resolved.maxToolCalls,
            fallbackReason = resolved.fallbackReason,
            resumed = isResume,
        )

        var lastEmitNanos = 0L
        fun publishSnapshot(force: Boolean) {
            val now = nanoTime()
            if (!force && now - lastEmitNanos < PROGRESS_THROTTLE_NANOS) return
            lastEmitNanos = now
            val encoded = tracker.snapshot().encodeForWire()
            latestSnapshots[toolCall.id] = encoded
            onProgress(
                AgentEvent.SubagentProgress(
                    round = parentRound,
                    toolCallId = toolCall.id,
                    subagentId = subagentId,
                    subagentType = profile.name,
                    snapshotJson = encoded,
                ),
            )
        }

        publishSnapshot(force = true)

        val usedToolCalls = AtomicInteger(0)
        var extensions: AgentRunExtensions = AgentRunExtensions.NONE
        fun childPolicy() = io.github.mangi.nexo.agent.runtime.OnDeviceToolBoundary.restrict(currentToolPolicy(), childController)
        fun workflowAllows(tool: String): Boolean {
            if (!readOnly && parentController.workflowPolicy?.requiresReadOnlySubagent() != true) return true
            return io.github.mangi.nexo.agent.capability.ToolEffectResolver.isVisibleInReadOnlyStage(
                toolId = tool,
                descriptor = capabilityDirectory?.describe(tool),
                allowWorkflowTools = false,
                allowSubagent = false,
            )
        }
        fun workflowAllowsCall(tool: String, argumentsJson: String): Boolean {
            if (!readOnly && parentController.workflowPolicy?.requiresReadOnlySubagent() != true) return true
            if (!workflowAllows(tool)) return false
            val parsed = runCatching { JSONObject(argumentsJson) }.getOrDefault(JSONObject())
            return io.github.mangi.nexo.agent.capability.ToolEffectResolver.isProvenReadOnlyCall(
                toolId = tool,
                arguments = parsed,
                descriptor = capabilityDirectory?.describe(tool),
                allowFixedTerminalRead = false,
            )
        }
        lateinit var childToolExecutor: AgentToolProtocol.ToolExecutor
        childToolExecutor = AgentToolProtocol.ToolExecutor { subCall -> RuntimeInvocationScope.withControllerSuspend(childController) {
            RuntimeInvocationScope.withNestedToolsSuspend(childToolExecutor) {
            childController.awaitIfPaused()
            if (!profile.isToolAllowed(subCall.name) || !childPolicy().isAllowed(subCall.name) || !workflowAllowsCall(subCall.name, subCall.argumentsJson)) {
                extensions.permissionChecked(subCall, false)
                recordRejectedChildTool(subCall, childController)
                AgentToolProtocol.ToolResult(
                    content = JSONObject()
                        .put("ok", false)
                        .put("code", "SUBAGENT_TOOL_FORBIDDEN")
                        .put(
                            "message",
                            "当前 Subagent (${profile.name}) 不允许调用工具 ${subCall.name}",
                        )
                        .toString(),
                )
            } else if (
                resolved.maxToolCalls != null &&
                usedToolCalls.incrementAndGet() > resolved.maxToolCalls
            ) {
                extensions.permissionChecked(subCall, false)
                recordRejectedChildTool(subCall, childController)
                AgentToolProtocol.ToolResult(
                    content = JSONObject()
                        .put("ok", false)
                        .put("code", "SUBAGENT_TOOL_BUDGET_EXCEEDED")
                        .put(
                            "message",
                            "当前 Subagent (${profile.name}) 已达到 ${resolved.maxToolCalls} 次工具调用预算；请基于已有结果完成汇报。",
                        )
                        .toString(),
                )
            } else {
                val denied = authorizeChildTool(subCall, childController) ?: if (!workflowAllowsCall(subCall.name, subCall.argumentsJson)) {
                    errorResult("SUBAGENT_TOOL_FORBIDDEN", "主任务已进入只读阶段，该操作未执行")
                } else null
                extensions.permissionChecked(subCall, denied == null)
                if (denied != null) {
                    recordRejectedChildTool(subCall, childController)
                    denied
                } else {
                    extensions.toolStarting(subCall)
                    baseToolExecutor.execute(subCall)
                }
            }
        } } }

        val subagentConfig = resolvedConfig.copy(
            systemPrompt = profile.buildSystemPrompt() + SubagentProfile.buildHandoffContextSuffix(promptScope) +
                if (readOnly) "\n本次子任务仅可只读调研，向主助手汇报依据。需要写入或授权时请说明原因并停止。" else "",
            subagentTools = false,
            supportsSearchSuggestions = false,
        )

        val metric = metricsScope?.child("subagent", subagentConfig, parentRound, toolCall.id)
        val operationId="${toolCall.id}-$subagentId"
        var childExecution: NexoExecutionRecorder? = null
        var childTranscript=emptyList<ConversationMessage>()
        var childContext: AgentContextSnapshot? = null
        var childBudgetBinding: AutoCloseable? = null
        var childBudgetLimitBinding: AutoCloseable? = null
        return try {
            childExecution=childExecutionFactory(operationId,subagentId,AgentRunBudgets.forSubagent(resolved.maxToolCalls),childController)
            childExecution?.start()
            childExecution?.prepareInput(replayHistory,prompt,0)
            val childBudget = childExecution?.request?.budget ?: AgentRunBudgets.forSubagent(resolved.maxToolCalls)
            val childEffectiveBudget = java.util.concurrent.atomic.AtomicReference(childBudget)
            childBudgetBinding = childController.observeApprovedBudgetIncreases(childEffectiveBudget::set)
            childBudgetLimitBinding = childController.observeBudgetLimits { limit ->
                childEffectiveBudget.updateAndGet { current -> current.intersect(limit) }
            }
            val childStartedAt = System.currentTimeMillis()
            fun childGrantExpiresAt(): Long {
                val duration = childEffectiveBudget.get().hardDurationMs ?: 30L * 60_000L
                return if (duration >= Long.MAX_VALUE - childStartedAt) Long.MAX_VALUE else childStartedAt + duration
            }
            val additional = profile.filterTools(mcpTools)
            fun authorizeSchema(descriptor: io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor, capabilities: AgentToolCapabilities) =
                NexoCapabilityPolicyAdapter.authorize(
                    descriptor, capabilities, childExecution?.request?.runId?.value
                        ?: NexoRunMapper.canonicalRunId(operationId).value,
                    highRiskApproved = allowHighRiskTools, validUntil = childGrantExpiresAt(),
                )
            val lazyToolCatalog = capabilityDirectory?.takeIf {
                subagentConfig.supportsTools
            }?.let { directory ->
                NexoLazyToolCatalog(
                    directory = directory,
                    toolAllowed = { name -> childPolicy().isAllowed(name) && profile.isToolAllowed(name) && toolAvailable(name) },
                    stageAllowed = ::workflowAllows,
                    discoveryAllowed = { childPolicy().allowsToolDiscovery(NexoToolDiscoveryCatalog.NAMES) },
                    additionalSchemas = additional,
                    registeredSchema = registeredSchema,
                    validUntil = childGrantExpiresAt(),
                    validUntilProvider = ::childGrantExpiresAt,
                    initialToolIdsProvider = { SubagentProfile.initialToolIds(profile, childPolicy(), toolAvailable) },
                    authorize = { descriptor -> authorizeSchema(descriptor, capabilitiesProvider()) },
                    modelAuthorization = ::authorizeSchema,
                )
            }
            extensions = extensionsFactory(childController, childToolExecutor, subagentConfig.model)
            val fallbackModels = runCatching { fallbackConfigsProvider(subagentConfig) }.getOrDefault(emptyList())
                .map { fb -> fb.copy(systemPrompt = subagentConfig.systemPrompt, subagentTools = false, supportsSearchSuggestions = false) }
            val candidateAttempts = listOf(subagentConfig) + fallbackModels
            var response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text? = null
            var lastError: Exception? = null
            for ((idx, attemptConfig) in candidateAttempts.withIndex()) {
                val progress = io.github.mangi.nexo.agent.model.ModelFallbackProgress()
                try {
                    response = AgentModelClient.completeSuspend(
                        config = attemptConfig,
                        provider = providerFactory(attemptConfig),
                        prompt = prompt,
                        toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                            extensions.executeToolSuspend(call) { childToolExecutor.execute(call) }
                        },
                        extensions = extensions,
                        history = replayHistory,
                        runController = childController,
                        skillContext = skillContext,
                        memoryContext = if (promptScope.characterId.isNotBlank()) AgentMemoryContext.DISABLED
                            else memoryContextForTask(prompt, attemptConfig.contextWindow),
                        additionalTools = additional,
                        executionContext = executionContext,
                        capabilitiesProvider = capabilitiesProvider,
                        lazyToolCatalog = lazyToolCatalog,
                        sessionId = "$conversationKey-$subagentId",
                        operationId = operationId,
                        toolFilter = { childPolicy().filterSchemas(profile.filterTools(it)) },
                        metricsScope = metric,
                        promptScope = promptScope.forSubagent(profile.name),
                        runBudget = childExecution?.request?.budget ?: AgentRunBudgets.forSubagent(resolved.maxToolCalls),
                        onTranscript = { transcript ->
                            childExecution?.saveCheckpoint(transcript, childContext)
                            childTranscript = transcript
                        },
                        onContextSnapshot = { snapshot ->
                            childExecution?.saveCheckpoint(childTranscript, snapshot)
                            childContext = snapshot
                        },
                        onEvent = { childEvent ->
                            progress.accept(childEvent)
                            childExecution?.record(childEvent)
                            metric?.accept(childEvent)
                            val force = tracker.onChildEvent(childEvent)
                            publishSnapshot(force = force)
                        },
                    )
                    break
                } catch (err: Exception) {
                    if (err is kotlinx.coroutines.CancellationException ||
                        err is io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
                    ) throw err
                    lastError = err
                    val canRetryNext = idx < candidateAttempts.lastIndex &&
                        !childController.isCancelled &&
                        progress.canRestart &&
                        io.github.mangi.nexo.agent.model.AgentModelFallbackPolicy.canTryNextOrderedModel(err)
                    if (!canRetryNext) throw err
                }
            }
            val finalResponse = response ?: throw (lastError ?: IllegalStateException("Subagent completed without response"))
            val updatedHistory = priorHistory +
                AgentConversationCodec.durableUserMessage(prompt, emptyList()).copy(
                    historyRunId = operationId, onDeviceOnly = childController.isOnDeviceOnly) +
                finalResponse.transcript
            SubagentSessionStore.complete(conversationKey, entry, updatedHistory)
            childExecution?.finish(AgentRuntimeWire.RunResult(operationId,true,finalResponse.content),cancelled=false)
            metric?.finish(true)
            tracker.markCompleted(finalResponse.content)
            publishSnapshot(force = true)

            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("subagent_id", subagentId)
                    .put("subagent_type", profile.name)
                    .put("description", description)
                    .put("model", modelLabel)
                    .put("provider_id", resolvedConfig.providerId)
                    .put("provider", resolvedConfig.providerName)
                    .put("model_id", resolvedConfig.model)
                    .put("model_source", resolved.modelSource.wireValue)
                    .put("reasoning_effort", resolvedConfig.effectiveReasoningEffort.wireValue)
                    .put("reasoning_source", resolved.reasoningSource.wireValue)
                    .put("context_window", resolvedConfig.contextWindow ?: JSONObject.NULL)
                    .put("max_tool_calls", resolved.maxToolCalls ?: JSONObject.NULL)
                    .apply { resolved.fallbackReason?.let { put("fallback_reason", it) } }
                    .put("status", SubagentActivitySnapshot.STATUS_COMPLETED)
                    .put("tool_calls", tracker.toolCount())
                    .put("summary", finalResponse.content)
                    .put(
                        "resume_hint",
                        "如需在此 Subagent 已有上下文基础上继续追问或深挖，可调用 subagent(resume=\"$subagentId\", prompt=\"...\", description=\"...\")。",
                    )
                    .toString(),
                command = latestSnapshots[toolCall.id],
            )
        } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            val childRunIdValue = childExecution?.request?.runId?.value ?: operationId
            val rootRunId = parentController.executionIdentity?.runId
                ?: childExecution?.request?.parentRunId
                ?: suspended.request.runId
            val enrichedSummary = runCatching {
                JSONObject(suspended.request.summaryJson.ifBlank { "{}" })
            }.getOrDefault(JSONObject())
                .put("child_run_id", childRunIdValue)
                .put("subagent_id", subagentId)
                .put("subagent_type", profile.name)
                .put("subagent_tool_call_id", toolCall.id)
                .toString()
            val linkedRequest = suspended.request.copy(
                runId = rootRunId,
                summaryJson = enrichedSummary,
            )
            // Transition childExecution cleanly to WAITING_FOR_APPROVAL so it is never stranded RUNNING.
            runCatching {
                childExecution?.suspendForApproval(suspended.request, childTranscript, childContext)
            }
            // Ensure the durable PendingApprovalEntity points at the root parentRunId with child metadata.
            runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val appCtx = io.github.mangi.nexo.agent.runtime.AgentAppContext.resolve() ?: return@withContext
                    val dao = io.github.mangi.nexo.storage.NexoRunDatabase.get(appCtx).pendingApprovalDao()
                    dao.find(linkedRequest.approvalId)?.let { existing ->
                        if (existing.runId != rootRunId.value || existing.summaryJson != enrichedSummary) {
                            dao.upsert(existing.copy(runId = rootRunId.value, summaryJson = enrichedSummary))
                        }
                    }
                }
            }
            tracker.markCancelled(tracker.partialOutput())
            publishSnapshot(force = true)
            throw io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException(linkedRequest)
        } catch (throwable: Throwable) {
            val partial = (throwable as? AgentModelExecutionException)?.let { ex ->
                val partialHistory = priorHistory +
                    AgentConversationCodec.durableUserMessage(prompt, emptyList()).copy(
                        historyRunId = operationId, onDeviceOnly = childController.isOnDeviceOnly) +
                    ex.transcript
                SubagentSessionStore.complete(conversationKey, entry, partialHistory)
                tracker.partialOutput()
            } ?: tracker.partialOutput()

            val rootCause = (throwable as? AgentModelExecutionException)?.cause ?: throwable
            val cancelled = parentController.abortFailure == null && childController.abortFailure == null && (
                parentController.isCancelled ||
                    childController.isCancelled ||
                    rootCause is AgentRunCancelledException ||
                    rootCause is kotlinx.coroutines.CancellationException
                )
            val errorMessage = if (cancelled) {
                "已停止"
            } else {
                throwable.message ?: throwable.javaClass.simpleName
            }
            runCatching { childExecution?.finish(AgentRuntimeWire.RunResult(operationId,false,"",errorMessage),cancelled) }
                .onFailure {
                    io.github.mangi.nexo.core.AndroidAgentLogger.error("Subagent execution terminal was not committed")
                }
            if (cancelled) {
                tracker.markCancelled(partial)
            } else {
                tracker.markFailed(errorMessage, partial)
            }
            publishSnapshot(force = true)

            if (parentController.isCancelled) {
                parentController.throwIfCancelled()
            }
            if (rootCause is kotlinx.coroutines.CancellationException) {
                throw rootCause
            }

            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", if (cancelled) "SUBAGENT_CANCELLED" else "SUBAGENT_FAILED")
                    .put("subagent_id", subagentId)
                    .put("subagent_type", profile.name)
                    .put("description", description)
                    .put("model", modelLabel)
                    .put("provider_id", resolvedConfig.providerId)
                    .put("provider", resolvedConfig.providerName)
                    .put("model_id", resolvedConfig.model)
                    .put("model_source", resolved.modelSource.wireValue)
                    .put("reasoning_effort", resolvedConfig.effectiveReasoningEffort.wireValue)
                    .put("reasoning_source", resolved.reasoningSource.wireValue)
                    .put("context_window", resolvedConfig.contextWindow ?: JSONObject.NULL)
                    .put("max_tool_calls", resolved.maxToolCalls ?: JSONObject.NULL)
                    .apply { resolved.fallbackReason?.let { put("fallback_reason", it) } }
                    .put(
                        "status",
                        if (cancelled) {
                            SubagentActivitySnapshot.STATUS_CANCELLED
                        } else {
                            SubagentActivitySnapshot.STATUS_FAILED
                        },
                    )
                    .put("message", errorMessage)
                    .apply {
                        if (partial.isNotBlank()) put("partial_output", partial)
                        if (!cancelled) {
                            put(
                                "resume_hint",
                                "可调用 subagent(resume=\"$subagentId\", prompt=\"继续完成未完部分\", description=\"$description\") 恢复执行，或由主 Agent 直接接手。",
                            )
                        }
                    }
                    .toString(),
                command = latestSnapshots[toolCall.id],
            )
        } finally {
            childBudgetBinding?.close()
            childBudgetLimitBinding?.close()
            runCatching { extensions.close() }
            metric?.finish(false, parentController.isUserCancelled || childController.isUserCancelled)
        }
    }

    fun executeProfileManagement(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        parentController.throwIfCancelled()
        val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
            ?: return errorResult("INVALID_ARGUMENTS", "subagent_profile 参数必须是合法的 JSON 对象")
        return when (val action = args.optString("action").trim().lowercase()) {
            "list" -> {
                val profiles = SubagentProfileCatalog.listAll()
                val items = JSONArray().also { array ->
                    profiles.forEach { profile ->
                        array.put(
                            JSONObject()
                                .put("name", profile.name)
                                .put("builtin", profile.builtin)
                                .put("description", profile.summary)
                                .put("when_to_use", profile.whenToUse)
                                .put("display_name", profile.displayName)
                                .put("default_context_window", profile.defaultContextWindow ?: JSONObject.NULL)
                                .put("default_max_tool_calls", profile.defaultMaxToolCalls ?: JSONObject.NULL)
                                .put("tools", JSONArray(profile.toolHighlights)),
                        )
                    }
                }
                AgentToolProtocol.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "list")
                        .put("agents_dir", SubagentProfileCatalog.defaultAgentsDir().absolutePath)
                        .put("profiles", items)
                        .toString(),
                )
            }

            "get" -> {
                val name = args.optString("name").trim().lowercase()
                if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "get 需要提供 name")
                val profile = SubagentProfileCatalog.get(name)
                    ?: return errorResult("SUBAGENT_NOT_FOUND", "未找到 Subagent Profile：$name")
                AgentToolProtocol.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "get")
                        .put("name", profile.name)
                        .put("builtin", profile.builtin)
                        .put("description", profile.summary)
                        .put("when_to_use", profile.whenToUse)
                        .put("display_name", profile.displayName)
                        .put("default_context_window", profile.defaultContextWindow ?: JSONObject.NULL)
                        .put("default_max_tool_calls", profile.defaultMaxToolCalls ?: JSONObject.NULL)
                        .put("model_preferences", JSONObject()
                            .put("reasoning", profile.modelRequirements.prefersReasoning)
                            .put("structured_output", profile.modelRequirements.prefersStructuredOutput)
                            .put("vision", profile.modelRequirements.prefersVision))
                        .put("tools", JSONArray(profile.toolHighlights))
                        .put("disallowed_tools", JSONArray(profile.disallowedTools.toList()))
                        .put("prompt", profile.roleInstruction)
                        .apply { profile.filePath?.let { put("file_path", it) } }
                        .toString(),
                )
            }

            "save" -> {
                val name = args.optString("name").trim().lowercase()
                val description = args.optString("description").trim()
                val whenToUse = args.optString("when_to_use").trim()
                val prompt = args.optString("prompt").trim()
                val explicitTools = args.optJSONArray("tools").toStringList()
                val permissionTools = SubagentPermissionCatalog.expandCategoryIds(
                    args.optJSONArray("permission_presets").toStringList(),
                )
                val tools = (explicitTools + permissionTools).distinct().ifEmpty {
                    if (args.has("permission_presets") || args.has("tools")) emptyList() else listOf("*")
                }
                val disallowedTools = (
                    args.optJSONArray("disallowed_tools").toStringList() +
                        SubagentPermissionCatalog.expandCategoryIds(
                            args.optJSONArray("disallowed_permission_presets").toStringList(),
                        )
                    ).distinct()
                runCatching {
                    SubagentProfileCatalog.saveCustomProfile(
                        name = name,
                        description = description,
                        whenToUse = whenToUse,
                        tools = tools,
                        disallowedTools = disallowedTools,
                        prompt = prompt,
                    )
                }.fold(
                    onSuccess = { saved ->
                        AgentToolProtocol.ToolResult(
                            content = JSONObject()
                                .put("ok", true)
                                .put("action", "save")
                                .put("name", saved.name)
                                .put("description", saved.summary)
                                .put("tools", JSONArray(saved.toolHighlights))
                                .put("file_path", saved.filePath.orEmpty())
                                .put("message", "已保存自定义 Subagent \"${saved.name}\"，现在可直接通过 subagent(subagent_type=\"${saved.name}\", ...) 调用。")
                                .toString(),
                        )
                    },
                    onFailure = { error ->
                        errorResult("SUBAGENT_SAVE_FAILED", error.message ?: "保存自定义 Subagent 失败")
                    },
                )
            }

            "delete" -> {
                val name = args.optString("name").trim().lowercase()
                if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "delete 需要提供 name")
                if (name in SubagentProfile.BUILTIN_NAMES) {
                    return errorResult("BUILTIN_SUBAGENT_IMMUTABLE", "内置 Subagent ($name) 不可删除")
                }
                val deleted = SubagentProfileCatalog.deleteCustomProfile(name)
                if (!deleted) {
                    return errorResult("SUBAGENT_NOT_FOUND", "未找到可删除的自定义 Subagent：$name")
                }
                AgentToolProtocol.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("action", "delete")
                        .put("name", name)
                        .toString(),
                )
            }

            else -> errorResult("INVALID_ARGUMENTS", "未知的 action：$action（可选：list, get, save, delete）")
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length())
            .mapNotNull { optString(it)?.trim()?.takeIf(String::isNotEmpty) }
    }

    private fun errorResult(code: String, message: String): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            content = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    private class StepTracker(
        private val subagentId: String,
        private val subagentType: String,
        private val description: String,
        private val prompt: String,
        private val model: String,
        private val provider: String,
        private val modelSource: String,
        private val reasoningEffort: String,
        private val reasoningSource: String,
        private val toolsSummary: String,
        private val maxToolCalls: Int?,
        private val fallbackReason: String?,
        private val resumed: Boolean,
    ) {
        private val lock = Any()
        private val steps = mutableListOf<SubagentStepSnapshot>()
        private var status = SubagentActivitySnapshot.STATUS_RUNNING
        private var currentAction = "正在思考…"
        private val roundTexts = linkedMapOf<Int, StringBuilder>()
        private var finalOutput = ""
        private var errorText: String? = null

        fun onChildEvent(event: AgentEvent): Boolean = synchronized(lock) {
            when (event) {
                is AgentEvent.RoundStarted -> {
                    currentAction = if (event.round <= 1) "正在思考…" else "第 ${event.round} 轮思考…"
                    true
                }

                is AgentEvent.AssistantBlockDelta -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (current.detail + event.delta).takeLast(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                            )
                        } else {
                            steps += SubagentStepSnapshot(
                                id = stepId,
                                kind = SubagentStepSnapshot.KIND_THINKING,
                                title = "思考",
                                detail = event.delta.takeLast(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_RUNNING,
                            )
                        }
                        currentAction = "正在思考…"
                        false
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        roundTexts.getOrPut(event.round) { StringBuilder() }.append(event.delta)
                        currentAction = "正在整理汇报…"
                        false
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.AssistantBlockEnd -> when (event.kind) {
                    AgentEvent.AssistantBlockKind.THINKING -> {
                        val stepId = "thinking-${event.round}-${event.index}"
                        val existingIndex = steps.indexOfFirst { it.id == stepId }
                        if (existingIndex >= 0) {
                            val current = steps[existingIndex]
                            steps[existingIndex] = current.copy(
                                detail = (event.replacementContent ?: current.detail)
                                    .trim()
                                    .takeLast(MAX_STEP_DETAIL_CHARS),
                                status = SubagentStepSnapshot.STATUS_SUCCESS,
                            )
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TEXT -> {
                        if (event.replacementContent != null) {
                            roundTexts[event.round] = StringBuilder(event.replacementContent)
                        }
                        true
                    }

                    AgentEvent.AssistantBlockKind.TOOL_CALL -> false
                }

                is AgentEvent.ToolStarted -> {
                    finishRunningThinkingSteps()
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val title = event.argsPreview.ifBlank { event.name }
                    val detail = event.command?.trim().orEmpty().take(MAX_STEP_DETAIL_CHARS)
                    if (steps.none { it.id == stepId }) {
                        steps += SubagentStepSnapshot(
                            id = stepId,
                            kind = SubagentStepSnapshot.KIND_TOOL,
                            title = title,
                            detail = detail,
                            status = SubagentStepSnapshot.STATUS_RUNNING,
                            toolName = event.name,
                        )
                    }
                    currentAction = title
                    true
                }

                is AgentEvent.ToolFinished -> {
                    val stepId = "tool-${event.round}-${event.toolCallId}"
                    val existingIndex = steps.indexOfLast { it.id == stepId }
                    val stepStatus = if (event.success == false) {
                        SubagentStepSnapshot.STATUS_FAILED
                    } else {
                        SubagentStepSnapshot.STATUS_SUCCESS
                    }
                    if (existingIndex >= 0) {
                        val current = steps[existingIndex]
                        val combinedDetail = listOfNotNull(
                            current.detail.takeIf { it.isNotBlank() },
                            event.resultSummary.trim().takeIf { it.isNotBlank() },
                        ).joinToString("\n").take(MAX_STEP_DETAIL_CHARS)
                        steps[existingIndex] = current.copy(
                            status = stepStatus,
                            detail = combinedDetail,
                        )
                    }
                    currentAction = "正在分析结果…"
                    true
                }

                else -> false
            }
        }

        fun markCompleted(content: String) = synchronized(lock) {
            finishRunningThinkingSteps()
            status = SubagentActivitySnapshot.STATUS_COMPLETED
            finalOutput = content.trim().take(MAX_OUTPUT_CHARS)
            val tools = toolCount()
            currentAction = if (tools > 0) "完成 · $tools 次工具调用" else "完成"
        }

        fun markFailed(error: String, partial: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_FAILED
            errorText = error.take(1_000)
            if (partial.isNotBlank()) finalOutput = partial.take(MAX_OUTPUT_CHARS)
            currentAction = error.lineSequence().firstOrNull()?.take(80) ?: "执行失败"
        }

        fun markCancelled(partial: String) = synchronized(lock) {
            finishAllRunningSteps(SubagentStepSnapshot.STATUS_FAILED)
            status = SubagentActivitySnapshot.STATUS_CANCELLED
            errorText = "已停止"
            if (partial.isNotBlank()) finalOutput = partial.take(MAX_OUTPUT_CHARS)
            currentAction = "已停止"
        }

        fun partialOutput(): String = synchronized(lock) {
            if (finalOutput.isNotBlank()) return finalOutput
            roundTexts.values
                .map { it.toString().trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
                .takeLast(MAX_OUTPUT_CHARS)
        }

        fun toolCount(): Int = synchronized(lock) {
            steps.count { it.kind == SubagentStepSnapshot.KIND_TOOL }
        }

        fun snapshot(): SubagentActivitySnapshot = synchronized(lock) {
            val liveOutput = if (finalOutput.isNotBlank()) {
                finalOutput
            } else {
                roundTexts.values.lastOrNull()?.toString()?.trim().orEmpty().takeLast(MAX_OUTPUT_CHARS)
            }
            SubagentActivitySnapshot(
                subagentId = subagentId,
                subagentType = subagentType,
                description = description,
                prompt = prompt,
                model = model,
                provider = provider,
                modelSource = modelSource,
                reasoningEffort = reasoningEffort,
                reasoningSource = reasoningSource,
                toolsSummary = toolsSummary,
                maxToolCalls = maxToolCalls,
                fallbackReason = fallbackReason,
                resumed = resumed,
                status = status,
                currentAction = currentAction,
                steps = steps.takeLast(MAX_STEPS),
                output = liveOutput,
                error = errorText,
            )
        }

        private fun finishRunningThinkingSteps() {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.kind == SubagentStepSnapshot.KIND_THINKING &&
                    step.status == SubagentStepSnapshot.STATUS_RUNNING
                ) {
                    steps[index] = step.copy(status = SubagentStepSnapshot.STATUS_SUCCESS)
                }
            }
        }

        private fun finishAllRunningSteps(terminalStatus: String) {
            for (index in steps.indices) {
                val step = steps[index]
                if (step.status == SubagentStepSnapshot.STATUS_RUNNING) {
                    steps[index] = step.copy(status = terminalStatus)
                }
            }
        }
    }

    companion object {
        private const val PROGRESS_THROTTLE_NANOS = 80_000_000L
        private const val MAX_STEP_DETAIL_CHARS = 2_000
        private const val MAX_OUTPUT_CHARS = 12_000
        private const val MAX_STEPS = 48
    }
}
