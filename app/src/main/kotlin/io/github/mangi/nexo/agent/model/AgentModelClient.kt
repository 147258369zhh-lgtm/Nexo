package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.run.ToolBatchSlot

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import io.github.zhh_lgtm.nexo.run.AgentRunBudgets
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.isDedicatedOpenAiImageModel
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.provider.GeminiModelCapabilities
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import org.json.JSONArray
import org.json.JSONObject

internal object AgentModelClient {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val traceFormatter = AgentTraceFormatter()

    fun loadConfig(): ModelConfig {
        val runtimeJson = Prefs.getString(Prefs.Keys.AGENT_RUNTIME_CONFIG_JSON)
        if (runtimeJson.isNotBlank()) {
            runCatching {
                json.decodeFromString<ModelConfig>(runtimeJson)
            }.getOrNull()?.let { runtime ->
                val thinkingAllowed = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)
                val effort = if (thinkingAllowed) {
                    runtime.effectiveReasoningEffort
                } else {
                    ReasoningEffort.OFF
                }
                return runtime.forHookSnapshot().copy(
                    terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
                    browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
                    deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
                    deviceSensitiveReadTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
                    deviceSensitiveActionTools =
                        Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
                    thinkingEnabled = effort.enablesReasoning,
                    reasoningEffort = effort,
                    autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
                    subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
                )
            }
        }
        return ModelConfig(
            providerId = "builtin-openai",
            providerName = "OpenAI",
            providerType = ProviderTypes.OPENAI_COMPATIBLE,
            providerSourceType = ProviderSourceRegistry.resolve(
                providerId = "builtin-openai",
                baseUrl = "https://api.openai.com/v1",
                providerType = ProviderTypes.OPENAI_COMPATIBLE,
            ),
            baseUrl = "https://api.openai.com/v1",
            apiKey = "",
            model = "gpt-5.5",
            modelDisplayName = "GPT-5.5",
            systemPrompt = BuiltinProviders.DEFAULT_SYSTEM_PROMPT,
            autoCompactionEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
            subagentTools = Prefs.isEnabled(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
            terminalTools = Prefs.isEnabled(Prefs.Keys.AGENT_TERMINAL_TOOLS),
            browserTools = Prefs.isEnabled(Prefs.Keys.AGENT_BROWSER_TOOLS),
            deviceDirectTools = Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS),
            deviceSensitiveReadTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS),
            deviceSensitiveActionTools =
                Prefs.isEnabled(Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS),
            thinkingEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED),
            reasoningEffort = ReasoningEffort.fromLegacy(
                Prefs.isEnabled(Prefs.Keys.AGENT_THINKING_ENABLED)
            ),
        )
    }

    fun complete(
        config: ModelConfig,
        prompt: String,
        toolExecutor: ToolExecutor,
        images: List<ModelImage> = emptyList(),
        history: List<ConversationMessage> = emptyList(),
        provider: AgentProviderClient = ProviderClientFactory.getClient(config),
        compactionConfig: ModelConfig = config,
        compactionProvider: AgentProviderClient? = null,
        runController: AgentRunController = AgentRunController(),
        skillContext: SkillContext = SkillContext.EMPTY,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        additionalTools: JSONArray = JSONArray(),
        executionContext: TerminalExecutionContext? = null,
        capabilitiesProvider: () -> AgentToolCapabilities = { AgentToolCapabilities(rootAvailable = false) },
        lazyToolCatalog: NexoLazyToolCatalog? = null,
        workflowModeInstruction: String? = null,
        sessionId: String = java.util.UUID.randomUUID().toString(),
        compactOnly: Boolean = false,
        compactionSelection: IntRange? = null,
        compactionSelections: List<IntRange> = emptyList(),
        operationId: String = sessionId,
        initialUserMessageId: String = "user-$operationId",
        initialSourcePluginIds: Set<String> = emptySet(),
        initialSourcePluginRequestIds: Set<String> = emptySet(),
        initialSupplementIndex: Int = 0,
        roleplayContext: RoleplayRunContext? = null,
        rewriteReply: Boolean = false,
        assistantScreenContext: String = "",
        toolFilter: ((JSONArray) -> JSONArray)? = null,
        onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
        onTranscript: (List<ConversationMessage>) -> Unit = {},
        initialRound: Int = 1,
        textOnlyFallback: Boolean = false,
        resumeToolResult: Boolean = false,
        simpleChat: Boolean = false,
        metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
        promptScope: PromptRunScope = PromptRunScope(),
        runBudget: RunBudget = AgentRunBudgets.default(),
        budgetGuard: AgentRunBudgetGuard = AgentRunBudgetGuard(runBudget, initialRound,
            approveSoftLimit = { io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation.await(runController, it) },
            approveHardLimit = { io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation.await(runController, it) }),
        extensions: AgentRunExtensions = AgentRunExtensions.NONE,
        maxParallelAgents: Int = io.github.mangi.nexo.data.model.SubagentSettings.DEFAULT_MAX_PARALLEL_AGENTS,
        captureModelMedia: (Int, List<ToolFile>) -> List<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference> = { _, _ -> emptyList() },
        hydrateHistoricalImage: ((String) -> String?)? = null,
        onEvent: (AgentEvent) -> Unit = {},
    ): ModelResponse.Text = kotlinx.coroutines.runBlocking(io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope.coroutineContext(runController)) {
        completeSuspend(
            config = config,
            prompt = prompt,
            toolExecutor = toolExecutor,
            images = images,
            history = history,
            provider = provider,
            compactionConfig = compactionConfig,
            compactionProvider = compactionProvider,
            runController = runController,
            skillContext = skillContext,
            memoryContext = memoryContext,
            additionalTools = additionalTools,
            executionContext = executionContext,
            capabilitiesProvider = capabilitiesProvider,
            lazyToolCatalog = lazyToolCatalog,
            workflowModeInstruction = workflowModeInstruction,
            sessionId = sessionId,
            compactOnly = compactOnly,
            compactionSelection = compactionSelection,
            compactionSelections = compactionSelections,
            operationId = operationId,
            initialUserMessageId = initialUserMessageId,
            initialSourcePluginIds = initialSourcePluginIds,
            initialSourcePluginRequestIds = initialSourcePluginRequestIds,
            initialSupplementIndex = initialSupplementIndex,
            roleplayContext = roleplayContext,
            rewriteReply = rewriteReply,
            assistantScreenContext = assistantScreenContext,
            toolFilter = toolFilter,
            onContextSnapshot = onContextSnapshot,
            onTranscript = onTranscript,
            initialRound = initialRound,
            textOnlyFallback = textOnlyFallback,
            resumeToolResult = resumeToolResult,
            simpleChat = simpleChat,
            metricsScope = metricsScope,
            promptScope = promptScope,
            runBudget = runBudget,
            budgetGuard = budgetGuard,
            extensions = extensions,
            maxParallelAgents = maxParallelAgents,
            captureModelMedia = captureModelMedia,
            hydrateHistoricalImage = hydrateHistoricalImage,
            onEvent = onEvent,
        )
    }

    suspend fun completeSuspend(
        config: ModelConfig,
        prompt: String,
        toolExecutor: ToolExecutor,
        images: List<ModelImage> = emptyList(),
        history: List<ConversationMessage> = emptyList(),
        provider: AgentProviderClient = ProviderClientFactory.getClient(config),
        compactionConfig: ModelConfig = config,
        compactionProvider: AgentProviderClient? = null,
        runController: AgentRunController = AgentRunController(),
        skillContext: SkillContext = SkillContext.EMPTY,
        memoryContext: AgentMemoryContext = AgentMemoryContext.DISABLED,
        additionalTools: JSONArray = JSONArray(),
        executionContext: TerminalExecutionContext? = null,
        capabilitiesProvider: () -> AgentToolCapabilities = { AgentToolCapabilities(rootAvailable = false) },
        lazyToolCatalog: NexoLazyToolCatalog? = null,
        workflowModeInstruction: String? = null,
        sessionId: String = java.util.UUID.randomUUID().toString(),
        compactOnly: Boolean = false,
        compactionSelection: IntRange? = null,
        compactionSelections: List<IntRange> = emptyList(),
        operationId: String = sessionId,
        initialUserMessageId: String = "user-$operationId",
        initialSourcePluginIds: Set<String> = emptySet(),
        initialSourcePluginRequestIds: Set<String> = emptySet(),
        initialSupplementIndex: Int = 0,
        roleplayContext: RoleplayRunContext? = null,
        rewriteReply: Boolean = false,
        assistantScreenContext: String = "",
        toolFilter: ((JSONArray) -> JSONArray)? = null,
        onContextSnapshot: (AgentContextSnapshot) -> Unit = {},
        onTranscript: (List<ConversationMessage>) -> Unit = {},
        initialRound: Int = 1,
        textOnlyFallback: Boolean = false,
        resumeToolResult: Boolean = false,
        simpleChat: Boolean = false,
        metricsScope: io.github.mangi.nexo.agent.runtime.AgentMetricScope? = null,
        promptScope: PromptRunScope = PromptRunScope(),
        runBudget: RunBudget = AgentRunBudgets.default(),
        budgetGuard: AgentRunBudgetGuard = AgentRunBudgetGuard(runBudget, initialRound,
            approveSoftLimit = { io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation.await(runController, it) },
            approveHardLimit = { io.github.mangi.nexo.agent.runtime.RunBudgetConfirmation.await(runController, it) }),
        extensions: AgentRunExtensions = AgentRunExtensions.NONE,
        maxParallelAgents: Int = io.github.mangi.nexo.data.model.SubagentSettings.DEFAULT_MAX_PARALLEL_AGENTS,
        captureModelMedia: (Int, List<ToolFile>) -> List<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference> = { _, _ -> emptyList() },
        hydrateHistoricalImage: ((String) -> String?)? = null,
        onEvent: (AgentEvent) -> Unit = {}
    ): ModelResponse.Text {
        val embedded = ProviderClientFactory.isEmbeddedClient(config, provider)
        val projectedHistory = ChatHistoryPrivacy.project(history, embedded)
        runController.dataBoundary.recordTranscript(
            projectedHistory,
            activeRunId = runController.executionIdentity?.runId?.value ?: runController.approvalPolicy?.runId,
        )
        if (embedded && projectedHistory !== history) runController.requireOnDeviceProcessing()
        val filtered = projectedHistory.size != history.size
        if (filtered && (compactOnly || rewriteReply || resumeToolResult)) {
            throw AgentModelFailure("PRIVATE_HISTORY_REQUIRES_LOCAL_MODEL", false, "此操作依赖原始历史，请使用设备上的内置模型。")
        }
        fun durableSnapshot(snapshot: AgentContextSnapshot?): AgentContextSnapshot? {
            // A cloud projection's turn counts and selection offsets refer to a different history.
            if (snapshot == null || filtered || rewriteReply) return null
            return snapshot
        }
        val provider = BudgetedAgentProvider.wrap(provider)
        // Signed tool responses must keep their original catalogue until the chain ends.
        // A catalogue containing only discovery tools would otherwise stay locked even
        // after tool_activate succeeds. Publish the policy-filtered schemas up front.
        val useLazyDiscovery = lazyToolCatalog != null && provider.capabilities.endpoint !in setOf(
            EndpointKind.ANTHROPIC_MESSAGES, EndpointKind.GEMINI_INTERACTIONS, EndpointKind.VERTEX_GENERATE_CONTENT,
        )
        val discoveryNames = if (useLazyDiscovery) io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog.NAMES else emptySet()
        if (useLazyDiscovery && !compactOnly && !rewriteReply && !textOnlyFallback && config.supportsTools) {
            lazyToolCatalog.restoreUsedTools(projectedHistory)
        }
        val effectiveCompactionProvider = compactionProvider ?: if (
            config.providerId == compactionConfig.providerId &&
                config.baseUrl == compactionConfig.baseUrl &&
                config.geminiEndpointMode == compactionConfig.geminiEndpointMode &&
                config.authMode == compactionConfig.authMode &&
                config.model == compactionConfig.model
        ) {
            provider
        } else {
            ProviderClientFactory.getClient(compactionConfig)
        }
        if (runBudget.costLimitMicros != null && runController.modelBudget == null) {
            throw AgentModelFailure("MODEL_COST_BUDGET_OWNER_REQUIRED", false, "费用预算缺少可靠执行记录，本次请求未启动。")
        }
        val webSchema = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject().put("name", "web_search")))
        var config = if (config.hostedWebSearchEnabled && (!io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().isAllowed("web_search") ||
                toolFilter?.invoke(webSchema)?.length() == 0)) config.copy(hostedWebSearchEnabled = false) else config
        config.validate()
        if (images.isNotEmpty() && !config.supportsImageInput) {
            throw AgentModelFailure(
                code = "MODEL_IMAGE_INPUT_UNSUPPORTED",
                retryable = false,
                message = "当前模型未声明图片输入能力。请在模型设置中启用“图片输入”，或切换到支持视觉的模型。",
            )
        }
        val prompt = if (compactOnly || rewriteReply || textOnlyFallback) prompt else extensions.input(prompt, images.size)
        // 这里已经拿到本次请求最终生效的模型；提示词注入在本次 complete 内只解析一次，
        // 主模型、备用模型与子 Agent 各自用自己实际生效的配置冻结同一份结果。
        val turnCount = projectedHistory.count { it.role == "user" && !it.contextSummary } + 1
        val promptInjection = if (compactOnly) ResolvedPromptInjection()
        else resolvePromptInjection(config, promptScope, roleplayContext, prompt, turnCount)
        require(initialRound > 0)
        val initialCapabilities = capabilitiesProvider()
        val initial = AgentPromptBuilder.buildInitialMessages(
            config,
            prompt,
            images,
            projectedHistory,
            skillContext,
            memoryContext,
            rootAvailable = initialCapabilities.rootAvailable,
            roleplayContext = roleplayContext,
            executionContext = executionContext,
            promptInjection = promptInjection,
            lazyToolDiscovery = useLazyDiscovery && lazyToolCatalog.enabled(),
            workflowModeInstruction = workflowModeInstruction,
            resumeToolResult = resumeToolResult,
            simpleChat = simpleChat,
            hydrateHistoricalImage = hydrateHistoricalImage,
        )
        val messages = initial.messages
        val systemCount = initial.systemCount
        val currentUserIndex = (0 until messages.length()).last { index ->
            messages.optJSONObject(index)?.let(AgentConversationCodec::isActualUserInput) == true
        }
        if (rewriteReply) {
            messages.put(currentUserIndex, AgentConversationCodec.userTextMessage(
                "请只改写下面这条角色回复，保持已有事实与实际工具结果，以当前角色设定改善表达。" +
                    "这不是重新执行任务；不得调用任何工具、重读设备、更新记忆或编造缺失证据。只输出替代正文。\n" +
                    "<reply_to_rewrite>\n$prompt\n</reply_to_rewrite>",
            ))
        } else if (!compactOnly && !resumeToolResult) {
            messages.getJSONObject(currentUserIndex).put("_nexo_message_id", initialUserMessageId)
                .put("_nexo_history_run", operationId).put("_nexo_history_local", runController.isOnDeviceOnly)
            AgentConversationCodec.writePluginSources(messages.getJSONObject(currentUserIndex),
                initialSourcePluginIds, initialSourcePluginRequestIds)
            AssistantScreenContextProjection.attach(messages.getJSONObject(currentUserIndex), assistantScreenContext)
        }
        if (!compactOnly && !resumeToolResult && config.providerType == ProviderTypes.GEMINI) {
            GeminiEphemeralState.markRunStart(messages.getJSONObject(currentUserIndex))
        }
        if (compactOnly || resumeToolResult) messages.remove(currentUserIndex)
        val transcript = JSONArray()
        val cloudToolsEnabled = runCatching {
            val context = io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContext()
            val cloud = io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository.resolveRuntimeConfig(context)
            cloud.settings.enabled || io.github.mangi.nexo.agent.cloud.CloudToolAvailability
                .isAvailable(AgentCloudToolCatalog.MEDIA, cloud)
        }.getOrDefault(false)
        fun toolsFor(capabilities: AgentToolCapabilities): JSONArray {
            if (simpleChat || rewriteReply || textOnlyFallback || !config.supportsTools) return JSONArray()
            val fullTools = AgentToolCatalog.build(
                terminalTools = config.terminalTools,
                browserTools = config.browserTools,
                deviceDirectTools = config.deviceDirectTools,
                deviceSensitiveReadTools = config.deviceSensitiveReadTools,
                deviceSensitiveActionTools = config.deviceSensitiveActionTools,
                skillGitHubDiscovery = true,
                skillGitHubInstall = true,
                memoryTools = memoryContext.enabled,
                memoryWritable = roleplayContext == null,
                capabilities = capabilities,
                localWebSearch = !config.usesHostedWebSearch,
                cloudTools = cloudToolsEnabled,
            )
            val published = ModelToolPublication.candidates(
                built = fullTools,
                additional = additionalTools,
                discover = useLazyDiscovery && !runController.isOnDeviceOnly,
                localSchemas = lazyToolCatalog?.let { it::localSchemas },
                authorizedSchemas = lazyToolCatalog?.let { it::authorizedSchemas },
                appendDiscovery = lazyToolCatalog?.let { it::appendDiscoverySchemas },
                filter = toolFilter,
                boundaryFilter = { schemas ->
                    io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().filterSchemas(schemas, discoveryNames)
                },
            )
            // 纯 AI 自动任务的自作用域工具不受全局工具边界白名单影响；它们只会随该次运行注入 additionalTools。
            for (i in 0 until additionalTools.length()) {
                val schema = additionalTools.optJSONObject(i) ?: continue
                val name = schema.optJSONObject("function")?.optString("name").orEmpty()
                if (name !in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES) continue
                var present = false
                for (j in 0 until published.length()) {
                    if (published.optJSONObject(j)?.optJSONObject("function")?.optString("name") == name) {
                        present = true
                        break
                    }
                }
                if (!present) published.put(JSONObject(schema.toString()))
            }
            return published
        }
        val tools = if (simpleChat || compactOnly || rewriteReply || textOnlyFallback) toolsFor(initialCapabilities)
            else extensions.prepare(messages, systemCount, toolsFor(initialCapabilities))
        val auditedProvider = object : SuspendingAgentProviderClient, AgentProviderClient by provider {
            override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                val projected = AgentPromptBuilder.forRequest(request, promptInjection)
                if (!compactOnly) runCatching {
                    io.github.mangi.nexo.agent.prompt.PromptAssemblyAuditStore.record(operationId, promptScope, projected, promptInjection)
                }
                val response = provider.complete(projected, runController, onEvent)
                if (!compactOnly && !rewriteReply) runCatching {
                    memoryContext.recordConfirmedUsage?.invoke(operationId, projected)
                }
                return response
            }

            override suspend fun completeSuspend(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                val projected = AgentPromptBuilder.forRequest(request, promptInjection)
                if (!compactOnly) runCatching {
                    io.github.mangi.nexo.agent.prompt.PromptAssemblyAuditStore.record(operationId, promptScope, projected, promptInjection)
                }
                val response = provider.completeSuspend(projected, runController, onEvent)
                if (!compactOnly && !rewriteReply) runCatching {
                    memoryContext.recordConfirmedUsage?.invoke(operationId, projected)
                }
                return response
            }
        }
        if (config.hostedWebSearchEnabled && extensions.tools(webSchema).length() == 0) config = config.copy(hostedWebSearchEnabled = false)
        val emitEvent: (AgentEvent) -> Unit = { event ->
            onEvent(event)
            if (!compactOnly && !rewriteReply && !textOnlyFallback) extensions.event(event)
        }
        emitEvent(
            AgentEvent.RunStarted(
                initialImages = images.size,
                initialImageBytes = images.sumOf { it.bytes },
                toolCount = tools.length(),
                terminalTools = config.terminalTools
            )
        )
        // A direct plug-in reply skips AgentLoop; it cannot settle a checklist or a goal.
        val processorCanComplete = runController.workflowPolicy?.let {
            it.mode in setOf(io.github.zhh_lgtm.nexo.kernel.api.RunMode.CHAT, io.github.zhh_lgtm.nexo.kernel.api.RunMode.SIMPLE)
        } ?: true
        if (!compactOnly && !rewriteReply && !textOnlyFallback && processorCanComplete) {
            var processedTranscript = emptyList<ConversationMessage>()
            val processedStream = StringBuilder()
            var processorBlockStarted = false
            fun processorDelta(chunk: String) {
                if (chunk.isEmpty()) return
                budgetGuard.checkDuration(); runController.throwIfStopped()
                require(processedStream.length.toLong() + chunk.length <= 256_000) { "PACKAGE_MESSAGE_OUTPUT_LIMIT" }
                if (!processorBlockStarted) {
                    // Isolated processor output arrives on a Binder callback thread. Do not reenter its locked hook chain here.
                    onEvent(AgentEvent.RoundStarted(initialRound, messages.length()))
                    onEvent(AgentEvent.AssistantBlockStart(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0))
                    processorBlockStarted = true
                }
                processedStream.append(chunk)
                onEvent(AgentEvent.AssistantBlockDelta(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0, chunk.length, chunk))
            }
            try {
                val processed = budgetGuard.watch(runController).use {
                    extensions.processStreaming(messages, systemCount, config.knownContextWindow, ::processorDelta).also {
                        budgetGuard.checkDuration(); runController.throwIfCancelled()
                    }
                }
                if (processed != null) {
                    val text = processed.text
                    if (!processorBlockStarted) processed.chunks.forEach(::processorDelta)
                    else if (text.startsWith(processedStream.toString())) processorDelta(text.substring(processedStream.length))
                    extensions.event(AgentEvent.AssistantBlockStart(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0))
                    val completed = listOf(ConversationMessage(role = "assistant", content = text,
                        historyRunId = operationId, onDeviceOnly = runController.isOnDeviceOnly))
                    processedTranscript = completed
                    onTranscript(completed)
                    emitEvent(AgentEvent.AssistantBlockEnd(initialRound, AgentEvent.AssistantBlockKind.TEXT, 0, contentChars = text.length,
                        replacementContent = text.takeIf { it != processedStream.toString() }))
                    emitEvent(AgentEvent.AssistantReceived(initialRound, text.length, "", emptyList()))
                    extensions.finished(true)
                    budgetGuard.checkDuration(); runController.throwIfCancelled()
                    return ModelResponse.Text(content = text, transcript = completed)
                }
                check(!processorBlockStarted) { "消息处理插件输出后不能撤销匹配" }
            } catch (failure: Throwable) {
                if (processedTranscript.isEmpty() && processedStream.isNotEmpty()) processedTranscript = listOf(
                    ConversationMessage("assistant", processedStream.toString(), historyRunId = operationId, onDeviceOnly = runController.isOnDeviceOnly))
                extensions.finished(false)
                throw AgentModelExecutionException(cause = runController.abortFailure ?: failure, contextSnapshot = null,
                    reasoningContent = "", transcript = processedTranscript)
            }
        }
        val publication = ModelToolPublication(
            messages = messages,
            initialSystemCount = systemCount,
            initialRootAvailable = initialCapabilities.rootAvailable,
            initialTools = tools,
            hasDiscoveryCatalog = lazyToolCatalog != null,
            rootAvailable = AgentToolCapabilities::rootAvailable,
            buildSystemMessages = { capabilities ->
                AgentPromptBuilder.buildSystemMessages(
                    config, skillContext, memoryContext, capabilities.rootAvailable, roleplayContext,
                    executionContext, taskPrompt = prompt, promptInjection = promptInjection,
                    lazyToolDiscovery = useLazyDiscovery && lazyToolCatalog.enabled(),
                    workflowModeInstruction = workflowModeInstruction,
                )
            },
            candidateTools = ::toolsFor,
            prepare = extensions::prepare,
            extensionTools = extensions::tools,
            revalidatePublished = { schemas ->
                io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load()
                    .filterSchemas(toolFilter?.invoke(schemas) ?: schemas)
            },
        )
        val loop = AgentLoop(
            embeddedModel = embedded,
            transcript = transcript,
            systemCount = systemCount,
            currentSystemCount = { publication.systemCount },
            operationId = operationId,
            onContextSnapshot = { snapshot -> durableSnapshot(snapshot)?.let(onContextSnapshot) },
            onTranscript = onTranscript,
            sessionId = sessionId,
            config = config,
            messages = messages,
            tools = tools,
            provider = auditedProvider,
            // 目录在运行内只增不减，可见不再等于可用：执行前用同一规则复核，
            // 中途失去的能力返回与目录过滤一致的错误码，而不是让底层接口给出含糊的失败。
            toolExecutor = AgentModelClient.ToolExecutor { call ->
                if (call.name !in io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES &&
                    !io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().allowsPublished(call.name, discoveryNames)
                ) {
                    return@ToolExecutor ToolResult(io.github.mangi.nexo.agent.tool.ToolCapabilityDenial
                        .from("GLOBAL_TOOL_BOUNDARY_DENIED").toJson().toString())
                }
                val denial = AgentToolRequirements.find(call.name)
                    ?.let { capabilitiesProvider().denial(call.name) }
                if (denial != null) return@ToolExecutor ToolResult(denial.toJson().toString())
                val lazyResult = lazyToolCatalog?.execute(
                    call.name,
                    JSONObject(call.argumentsJson.ifBlank { "{}" }),
                )
                if (lazyResult != null) return@ToolExecutor ToolResult(lazyResult.toString())
                toolExecutor.execute(call)
            },
            runController = runController,
            traceFormatter = traceFormatter,
            onEvent = emitEvent,
            lazyDiscovery = useLazyDiscovery,
            captureModelMedia = captureModelMedia,
            purpose = when {
                rewriteReply -> ProviderRequestPurpose.REPLY_REWRITE
                textOnlyFallback -> ProviderRequestPurpose.FALLBACK
                else -> ProviderRequestPurpose.CHAT
            },
            roleplayContext = roleplayContext,
            initialSupplementIndex = initialSupplementIndex,
            initialRound = initialRound,
            toolsForRound = { publication.forRound(capabilitiesProvider()) },
            metricsScope = metricsScope,
            budgetGuard = budgetGuard,
            maxParallelAgents = maxParallelAgents,
            // 批次并发只取本地 descriptor，且插件/包 Hook 运行仍保持原有串行顺序。
            toolBatchSlot = if (extensions === AgentRunExtensions.NONE) {
                NexoToolDescriptors::batchSlot
            } else {
                { _ -> ToolBatchSlot.SERIAL }
            },
            compactionConfig = if (embedded && runController.isOnDeviceOnly) config else compactionConfig,
            compactionProvider = if (embedded && runController.isOnDeviceOnly) provider else effectiveCompactionProvider,
            promptInjection = promptInjection,
        )
        val result = try {
            budgetGuard.watch(runController).use {
                (if (compactOnly) loop.compactOnly(compactionSelection, compactionSelections) else loop.run()).also {
                    budgetGuard.checkDuration()
                    runController.throwIfCancelled()
                }
            }.also { runController.throwIfCancelled() }
        } catch (suspended: io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException) {
            onTranscript(AgentConversationCodec.transcript(transcript, 0, loop.sensitiveToolCallIdsSnapshot()))
            durableSnapshot(loop.contextSnapshot())?.let(onContextSnapshot)
            throw suspended
        } catch (throwable: Throwable) {
            if (!compactOnly && !rewriteReply && !textOnlyFallback) extensions.finished(false)
            throw AgentModelExecutionException(
                cause = runController.abortFailure ?: throwable,
                contextSnapshot = durableSnapshot(loop.contextSnapshot()),
                reasoningContent = loop.reasoningSnapshot(),
                transcript = AgentToolBatchRecovery.completeInterrupted(AgentConversationCodec.transcript(
                    transcript,
                    0,
                    loop.sensitiveToolCallIdsSnapshot(),
                )),
            )
        }
        if (!compactOnly && !rewriteReply && !textOnlyFallback) extensions.finished(true)
        return ModelResponse.Text(
            content = result.content,
            contextSnapshot = durableSnapshot(loop.contextSnapshot()),
            reasoningContent = result.reasoningContent,
            transcript = AgentConversationCodec.transcript(
                transcript,
                0,
                result.sensitiveToolCallIds,
            ),
        )
    }

    /** 注入只是附加内容：模型标识不完整时仍解析全局/会话等作用域，解析失败时保持原始提示，不中断请求。 */
    private fun resolvePromptInjection(
        config: ModelConfig,
        scope: PromptRunScope,
        roleplay: RoleplayRunContext?,
        latestUserText: String = "",
        turnCount: Int = 1,
    ): ResolvedPromptInjection =
        runCatching {
            PromptInjectionStore.resolve(
                config,
                scope,
                io.github.mangi.nexo.agent.prompt.PromptMacroContext(
                    roleplay?.card,
                    roleplay?.userName ?: "用户",
                    roleplay?.userDescription.orEmpty(),
                ),
                latestUserText = latestUserText,
                turnCount = turnCount,
            )
        }.onSuccess { resolved ->
            if (resolved.skippedScopes.isNotEmpty()) {
                runCatching {
                    AndroidAgentLogger.warn("Prompt injection skipped invalid scopes=${resolved.skippedScopes.joinToString(",")}")
                }
            }
        }.getOrElse { ResolvedPromptInjection() }

    internal fun ModelConfig.validate() {
        require(baseUrl.isNotBlank()) { "请先配置 API 地址" }
        when {
            authMode == ProviderAuthModes.API_KEY -> require(
                apiKey.isNotBlank() ||
                    openAiEndpointMode == io.github.mangi.nexo.data.model.EmbeddedMagpieConnection.GATEWAY_MODE ||
                    ProviderEndpoint.isLocalOrPrivate(baseUrl),
            ) { "请先配置 API Key" }
            ProviderAuthModes.isOAuth(authMode) -> {
                require(providerId.isNotBlank()) { "账号登录缺少服务商标识，请重新选择服务商" }
                require(apiKey.isEmpty()) { "账号登录配置不能包含 API Key" }
            }
            else -> error("不支持的服务商认证方式")
        }
        require(model.isNotBlank()) { "请先配置模型名" }
        if (model.isDedicatedOpenAiImageModel()) throw AgentModelFailure(
            "IMAGE_MODEL_IS_NOT_CHAT", false, "这是专用生图模型，请在模型策略中选为默认生图，再用支持工具的聊天模型发起请求。",
        )
        require(
            reasoningCapabilities?.mandatory != true ||
                effectiveReasoningEffort != ReasoningEffort.OFF
        ) { "当前模型强制启用思考，不能选择 Off 或禁用思考权限" }
        if (extraBodyJson.isNotBlank()) {
            runCatching { JSONObject(extraBodyJson) }
                .getOrElse { throwable ->
                    error("额外请求体 JSON 无效：${throwable.message ?: throwable.javaClass.simpleName}")
                }
        }
    }

    fun buildUserHistoryMessage(
        text: String,
        images: List<ModelImage>,
    ): ConversationMessage =
        AgentConversationCodec.durableMessage(AgentConversationCodec.userMessage(text, images))

    internal fun summarizeOpenUriArguments(argumentsJson: String): String =
        traceFormatter.summarizeOpenUriArguments(argumentsJson)

    internal fun summarizeBrowserToolArguments(argumentsJson: String): String =
        traceFormatter.summarizeBrowserArguments(argumentsJson)

    internal fun summarizeToolResult(toolName: String, result: ToolResult): String =
        traceFormatter.summarizeResult(toolName, result)

    @Serializable
    data class ModelConfig(
        val providerId: String = "",
        val providerName: String = "",
        val providerType: String = ProviderTypes.OPENAI_COMPATIBLE,
        val providerSourceType: String = "",
        val baseUrl: String,
        val apiKey: String,
        val model: String,
        val modelDisplayName: String = "",
        val contextWindow: Int? = null,
        val systemPrompt: String,
        val anthropicVersion: String = AnthropicProviderSetting.DEFAULT_ANTHROPIC_VERSION,
        val openAiEndpointMode: String = OpenAiEndpointMode.CHAT_COMPLETIONS,
        val hostedWebSearchEnabled: Boolean = false,
        val supportsSearchSuggestions: Boolean = false,
        /**
         * Model configuration maps an unknown catalog capability to false before Runtime so
         * providers do not receive unsupported tool declarations. The default remains true for
         * older serialized Runtime payloads that predate explicit capability fields.
         */
        val supportsTools: Boolean = true,
        /** Older runtime payloads remain readable; model-backed requests set this explicitly. */
        val supportsImageInput: Boolean = true,
        val terminalTools: Boolean = false,
        val browserTools: Boolean = true,
        val deviceDirectTools: Boolean = true,
        val deviceSensitiveReadTools: Boolean = false,
        val deviceSensitiveActionTools: Boolean = false,
        val thinkingEnabled: Boolean = false,
        val reasoningEffort: ReasoningEffort? = null,
        val reasoningCapabilities: ModelReasoningCapabilities? = null,
        val extraBodyJson: String = "",
        val customHeaders: List<CustomHeader> = emptyList(),
        val customBody: List<CustomBody> = emptyList(),
        val autoCompactionEnabled: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED),
        val subagentTools: Boolean = Prefs.Keys.BOOLEAN_DEFAULTS.getValue(Prefs.Keys.AGENT_SUBAGENT_ENABLED),
        val authMode: String = ProviderAuthModes.API_KEY,
        val geminiEndpointMode: String = "",
        /** True if this run started in the shared order, not at a dedicated selection. */
        val fromGlobalModelOrder: Boolean = false,
        val supportsStructuredOutput: Boolean = false,
        val allowInsecureHttp: Boolean = false,
    ) {
        fun isEmbeddedLocalTextModel(): Boolean = providerId in setOf(
            "nexo-local-model-runtime-builtin",
            "nexo-local-model-runtime-gguf",
            "nexo-local-model-runtime-mnn",
        )

        /** Remote preferences are readable by hooks outside the app's process. */
        fun forHookSnapshot(): ModelConfig = copy(
            baseUrl = "",
            apiKey = "",
            extraBodyJson = "",
            customHeaders = emptyList(),
            customBody = emptyList(),
        )

        val usesHostedWebSearch: Boolean
            get() = hostedWebSearchEnabled && when (providerType) {
                ProviderTypes.OPENAI_COMPATIBLE -> openAiEndpointMode == OpenAiEndpointMode.RESPONSES
                ProviderTypes.GEMINI -> geminiEndpointMode == io.github.mangi.nexo.data.model.GeminiEndpointMode.AI_STUDIO &&
                    supportsSearchSuggestions && GeminiModelCapabilities.supportsHostedSearch(model)
                else -> false
            }

        val hostedWebSearchToolName: String
            get() = if (providerType == ProviderTypes.GEMINI) "google_search" else "web_search"

        val effectiveReasoningEffort: ReasoningEffort
            get() = reasoningEffort ?: ReasoningEffort.fromLegacy(thinkingEnabled)

        /** Declared provider window; missing metadata uses the conservative compaction fallback. */
        val knownContextWindow: Int?
            get() = contextWindow?.takeIf { it > 0 }
    }

    @Serializable
    data class ConversationMessage(
        val role: String,
        val content: String = "",
        val contentJson: String = "",
        val toolCallId: String = "",
        val reasoningContent: String = "",
        val toolCallsJson: String = "",
        val contextSummary: Boolean = false,
        val compactedUserTurns: Int = 0,
        val summaryThroughUserTurn: Int = 0,
        val messageId: String = "",
        val historyRunId: String = "",
        val onDeviceOnly: Boolean? = null,
        val dataOrigins: Set<String> = emptySet(),
        val sourcePluginIds: Set<String> = emptySet(),
        val sourcePluginRequestIds: Set<String> = emptySet(),
        @SerialName("_nexo_boundary_sensitive") val boundarySensitive: Boolean? = null,
        @SerialName("_nexo_image_refs") val imageRefs: List<String> = emptyList(),
        @SerialName("_nexo_source_model") val sourceModelKey: String = "",
    )

    fun interface ToolExecutor {
        suspend fun execute(toolCall: ToolCall): ToolResult
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
        val round: Int = 1,
        val invalidArgumentShape: Boolean = false,
    )

    data class ToolResult(
        val content: String,
        val images: List<ModelImage> = emptyList(),
        /**
         * 敏感结果仍会供当前 Agent loop 使用，但工具参数与原始结果不会进入持久会话。
         * 最终 assistant 自己组织的答复不受此标记影响。
         */
        val sensitive: Boolean = false,
        /** Overrides source-based egress classification, for data-free denial receipts. */
        val boundarySensitive: Boolean? = null,
        val command: String? = null,
        val files: List<ToolFile> = emptyList(),
        /** Verified locally captured receipts, separate from untrusted remote result JSON. */
        val artifacts: List<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference> = emptyList(),
    )
    data class ToolFile(val name: String, val mediaType: String, val bytes: ByteArray)

    /** 图片引用：入口侧可为本地 URI/路径，进入模型协议前必须解析为远程 URL 或 data URL。 */
    data class ModelImage(
        val reference: String,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        /** 截图已具有可上传编码，跨进程物化时保留字节，不走附件转码。 */
        val preserveOriginal: Boolean = false,
    )

    sealed interface ModelResponse {
        data class Text(
            val content: String,
            val reasoningContent: String = "",
            val transcript: List<ConversationMessage> = emptyList(),
            val contextSnapshot: AgentContextSnapshot? = null,
        ) : ModelResponse
    }

}

internal class AgentModelExecutionException(
    cause: Throwable,
    val reasoningContent: String,
    val transcript: List<AgentModelClient.ConversationMessage>,
    val contextSnapshot: AgentContextSnapshot? = null,
) : RuntimeException(cause.message ?: cause.javaClass.simpleName, cause)
