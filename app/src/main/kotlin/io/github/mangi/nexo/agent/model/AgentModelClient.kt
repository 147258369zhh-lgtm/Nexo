package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptMacroContext
import io.github.mangi.nexo.agent.roleplay.promptMacros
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
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import org.json.JSONArray
import org.json.JSONObject

internal object AgentModelClient {
    private val traceFormatter = AgentTraceFormatter()

    suspend fun completeSuspend(
        config: ModelConfig,
        prompt: String,
        toolExecutor: AgentToolProtocol.ToolExecutor,
        images: List<AgentToolProtocol.ModelImage> = emptyList(),
        history: List<ConversationMessage> = emptyList(),
        provider: AgentProviderClient = ProviderClientFactory.getClient(config),
        compactionConfig: ModelConfig? = config,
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
        captureModelMedia: (Int, List<AgentToolProtocol.ToolFile>) -> List<RunArtifactReference> = { _, _ -> emptyList() },
        hydrateHistoricalImage: ((String) -> String?)? = null,
        onEvent: (AgentEvent) -> Unit = {}
    ): AgentModelResponse.Text {
        val embedded = ProviderClientFactory.isEmbeddedClient(config, provider)
        val runHistory = ModelRunHistory(
            history, embedded, runController, { runController.approvalPolicy?.runId },
            compactOnly, rewriteReply, resumeToolResult, ChatHistoryPrivacy::project,
        )
        val projectedHistory = runHistory.messages
        val provider = BudgetedAgentProvider.wrap(provider)
        // Signed continuations retain their existing declarations and can append new activations.
        val localChat = embedded && !compactOnly && !rewriteReply && !textOnlyFallback &&
            LocalChatToolSchemaSelection.enabled(
                config, runController.workflowPolicy?.mode, promptScope, simpleChat, lightweightChatToolsEnabled,
            )
        val useLazyDiscovery = lazyToolCatalog != null && !compactOnly && !rewriteReply && !textOnlyFallback &&
            config.supportsTools
        val defaultDiscovery = !embedded && !runController.isOnDeviceOnly && provider.capabilities.endpoint !in setOf(
            EndpointKind.ANTHROPIC_MESSAGES, EndpointKind.GEMINI_INTERACTIONS, EndpointKind.VERTEX_GENERATE_CONTENT,
        )
        val discoveryNames = if (useLazyDiscovery) io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog.NAMES else emptySet()
        var restoreTools = useLazyDiscovery && !compactOnly && !rewriteReply && !textOnlyFallback && config.supportsTools
        val effectiveCompactionProvider = config.compactionClient(
            provider, compactionConfig, compactionProvider, ProviderClientFactory::getClient,
        )
        val admission = ModelRequestAdmission(
            requested = config,
            costLimited = runBudget.costLimitMicros != null,
            hasBudgetOwner = { runController.modelBudget != null },
            hasImages = images.isNotEmpty(),
            webAllowed = { io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().isAllowed("web_search") },
            toolFilter = toolFilter,
            gatewayManaged = provider is GatewayClient,
        )
        var config = admission.config
        val prompt = if (compactOnly || rewriteReply || textOnlyFallback) prompt else extensions.input(prompt, images.size)
        // 这里已经拿到本次请求最终生效的模型；提示词注入在本次 complete 内只解析一次，
        // 主模型、备用模型与子 Agent 各自用自己实际生效的配置冻结同一份结果。
        val turnCount = projectedHistory.count { it.role == "user" && !it.contextSummary } + 1
        val promptInjection = if (compactOnly) ResolvedPromptInjection()
        else ModelPromptInjectionResolver.resolve(
            loadConfig = PromptInjectionStore::load,
            model = config,
            scope = promptScope,
            macros = roleplayContext?.let { it.card.promptMacros(it.userName, it.userDescription) }
                ?: PromptMacroContext(),
            latestUserText = prompt,
            turnCount = turnCount,
            onSkippedScopes = { skipped ->
                AndroidAgentLogger.warn("Prompt injection skipped invalid scopes=${skipped.joinToString(",")}")
            },
        )
        require(initialRound > 0)
        val initialCapabilities = capabilitiesProvider()
        suspend fun platformSummary(capabilities: AgentToolCapabilities): PromptPlatformSummary {
            val summary = AgentPromptRuntimeSummaryProvider.resolve(executionContext?.linuxReady)
            if (!config.supportsTools || lazyToolCatalog == null || runController.isOnDeviceOnly) return summary
            val exposed = io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load()
                .filterSchemas(toolFilter?.invoke(JSONArray(additionalTools.toString())) ?: additionalTools)
            val ids = (0 until exposed.length()).mapNotNull {
                exposed.optJSONObject(it)?.optJSONObject("function")?.optString("name")
            }.toSet()
            return summary.copy(mcpIndex = lazyToolCatalog.mcpIndex(capabilities, ids))
        }
        val initialRuntimeSummary = if (!simpleChat && !config.isEmbeddedLocalTextModel() &&
            !(promptInjection.basePromptPolicy == io.github.mangi.nexo.agent.prompt.PromptBasePolicy.MINIMAL && !config.supportsTools)
        ) platformSummary(initialCapabilities) else null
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
            runtimeSummary = initialRuntimeSummary,
            hydrateHistoricalImage = hydrateHistoricalImage,
        )
        val messages = initial.messages
        val systemCount = initial.systemCount
        PromptConversationBuilder.prepareCurrentTurn(
            messages, config.providerType, prompt, operationId, initialUserMessageId,
            initialSourcePluginIds, initialSourcePluginRequestIds, assistantScreenContext,
            compactOnly = compactOnly, rewriteReply = rewriteReply, resumeToolResult = resumeToolResult,
            onDeviceOnly = { runController.isOnDeviceOnly },
        )
        val transcript = JSONArray()
        val cloudToolsEnabled = try {
            io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContextOrNull()?.let { context ->
                val cloud = io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository.resolveRuntimeConfig(context)
                cloud.settings.enabled || io.github.mangi.nexo.agent.cloud.CloudToolAvailability
                    .isAvailable(AgentCloudToolCatalog.MEDIA, cloud)
            } ?: false
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException || failure is InterruptedException ||
                failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
            AndroidAgentLogger.warn("云工具配置读取失败，请检查服务商设置后重试（${failure.javaClass.simpleName}）")
            false
        }
        val cliOptIn = useLazyDiscovery && !embedded && config.terminalTools && FreeHandTools.strong(config) &&
            executionContext?.linuxEnvironment == TerminalEnvironment.UBUNTU &&
            SettingsDataStore.applicationContextOrNull() != null && try {
                SettingsDataStore.cliFirstEnabled()
            } catch (failure: java.io.IOException) {
                AndroidAgentLogger.warn("CLI 偏好读取失败，保留常规工具（${failure.javaClass.simpleName}）")
                false
            }
        val selfToolNames = io.github.mangi.nexo.fork.tasks.ScheduledTaskSelfTools.NAMES.filter { name ->
            (0 until additionalTools.length()).any { index ->
                additionalTools.optJSONObject(index)?.optJSONObject("function")?.optString("name") == name
            }
        }.toSet()
        fun appendSelfTools(schemas: JSONArray): JSONArray {
            val existing = (0 until schemas.length()).mapNotNull { index ->
                schemas.optJSONObject(index)?.optJSONObject("function")?.optString("name")
            }.toSet()
            for (index in 0 until additionalTools.length()) {
                val schema = additionalTools.optJSONObject(index) ?: continue
                val name = schema.optJSONObject("function")?.optString("name").orEmpty()
                if (name in selfToolNames && name !in existing) schemas.put(JSONObject(schema.toString()))
            }
            return schemas
        }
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
            val ordinaryLocal = localChat && runController.workflowPolicy?.mode.let {
                it == null || it == io.github.zhh_lgtm.nexo.kernel.api.RunMode.CHAT
            }
            val offeredExtras = if (FreeHandTools.strong(config) && !embedded) additionalTools else JSONArray().also { allowed ->
                for (i in 0 until additionalTools.length()) {
                    val tool = additionalTools.optJSONObject(i) ?: continue
                    if (tool.optJSONObject("function")?.optString("name") != FreeHandTools.COMPACT) allowed.put(tool)
                }
            }
            lazyToolCatalog?.updateModelSchemas(fullTools, offeredExtras)
            if (restoreTools) {
                restoreTools = false
                lazyToolCatalog?.restoreUsedTools(projectedHistory)
            }
            val matches = lazyToolCatalog?.matchMcp(prompt, capabilities).orEmpty()
            // Signed providers freeze the first declaration set. Count only tools this
            // run may actually publish before switching them to compact discovery.
            val signedSelection = if (!defaultDiscovery && !embedded && !runController.isOnDeviceOnly &&
                useLazyDiscovery && !cliOptIn
            ) {
                val offered = JSONArray()
                for (schemas in listOf(fullTools, offeredExtras)) {
                    for (index in 0 until schemas.length()) offered.put(schemas.getJSONObject(index))
                }
                lazyToolCatalog.authorizedSchemas(offered, capabilities, matches + promptInjection.recommendedTools)
            } else null
            val oversized = if (signedSelection == null) ModelToolPublication.exceedsToolLimit(fullTools, offeredExtras)
                else ModelToolPublication.exceedsToolLimit(signedSelection, JSONArray())
            val discover = useLazyDiscovery && lazyToolCatalog.enabled() &&
                (defaultDiscovery || oversized || cliOptIn)
            val compact = oversized || (!embedded && config.knownContextWindow?.let { it <= 8192 } == true)
            val cliFirst = discover && FreeHandTools.cliFirst(config, cliOptIn, cliOptIn && executionContext?.linuxReady == true)
            val recommendations = promptInjection.recommendedTools + matches +
                (if (FreeHandTools.strong(config) && !embedded) setOf(FreeHandTools.COMPACT) else emptySet()) +
                (if (cliFirst) setOf("terminal") else emptySet())
            val candidates = ModelToolPublication.candidates(
                built = fullTools,
                additional = offeredExtras,
                discover = discover,
                localSchemas = lazyToolCatalog?.let { catalog ->
                    { schemas -> catalog.localSchemas(schemas, recommendations, capabilities, compact) }
                },
                authorizedSchemas = lazyToolCatalog?.let { catalog ->
                    { schemas ->
                        val compactIds = if (compact && catalog.enabled())
                            catalog.initialSelection(recommendations, true) + catalog.activeToolIds(capabilities) else null
                        if (signedSelection != null && compactIds == null) signedSelection
                        else catalog.authorizedSchemas(schemas, capabilities, recommendations.toSet(), compactIds)
                    }
                },
                appendDiscovery = lazyToolCatalog?.let { it::appendDiscoverySchemas },
                filter = toolFilter,
                boundaryFilter = { schemas ->
                    io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().filterSchemas(schemas, discoveryNames)
                },
            )
            if (cliFirst && lazyToolCatalog != null) {
                return appendSelfTools(FreeHandTools.select(candidates, lazyToolCatalog.activeToolIds(capabilities)))
            }
            if (discover || !ordinaryLocal || runController.isOnDeviceOnly || lazyToolCatalog == null) return appendSelfTools(candidates)
            return appendSelfTools(io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().filterSchemas(
                lazyToolCatalog.appendDiscoverySchemas(candidates), discoveryNames,
            ))
        }
        val tools = if (simpleChat || compactOnly || rewriteReply || textOnlyFallback) toolsFor(initialCapabilities)
            else extensions.prepare(messages, systemCount, toolsFor(initialCapabilities))
        val requestPublication = ModelRequestPublication(initialRound) { round, names ->
            runCatching {
                io.github.mangi.nexo.application.diagnostics.WorkflowTrace.tools(
                    io.github.mangi.nexo.data.datastore.SettingsDataStore.applicationContext(), operationId, round, names,
                )
            }
        }
        var liveSummary = initialRuntimeSummary
        var lastUsage: io.github.mangi.nexo.agent.runtime.AgentTokenUsage? = null
        val meterStartedNanos = System.nanoTime()
        val auditedProvider = AuditedModelProvider(
            provider, requestPublication, promptInjection, promptScope, operationId,
            compactOnly = compactOnly,
            rewriteReply = rewriteReply,
            thresholdPercent = ContextBudgetPolicy::currentThresholdPercent,
            audit = io.github.mangi.nexo.agent.prompt.promptAssemblyAuditStore,
            confirmUsage = memoryContext.recordConfirmedUsage,
            dynamicTail = if (initialRuntimeSummary == null || compactOnly || rewriteReply || textOnlyFallback) null else { request ->
                val estimated = AgentModelContextBudgetPolicy.estimateMessages(request.messages) +
                    AgentModelContextBudgetPolicy.estimateTextTokens(request.effectiveTools.toString())
                val context = request.effectiveConfig.knownContextWindow?.takeIf { it > 0 }
                    ?.let { "${(estimated.toLong() * 100 / it).coerceAtMost(999)}%" } ?: "?"
                val usage = lastUsage
                val cache = usage?.inputTokens?.takeIf { it > 0 }?.let { input ->
                    usage?.cachedTokens?.let { "${(it.toLong() * 100 / input).coerceAtMost(100)}%" }
                } ?: "?"
                val cost = usage?.upstreamCost?.let { "$it ${usage.upstreamCurrency ?: "USD"}" } ?: "?"
                val seconds = (System.nanoTime() - meterStartedNanos).coerceAtLeast(0) / 1_000_000_000
                val limit = budgetGuard.effectiveBudget().hardToolCalls?.toString() ?: "∞"
                "${PlatformCapabilityPrompt.live(checkNotNull(liveSummary))}\n" +
                    (if (cliOptIn && executionContext?.linuxReady == true && FreeHandTools.canPreferCli(request.effectiveTools)) {
                        "优先使用 Ubuntu terminal 完成命令行任务。需要其他能力时先用工具发现和激活，遵守权限与审批。\n"
                    } else "") +
                    "Meter ctx=$context cache=$cache last_cost=$cost elapsed=${seconds}s tools=${budgetGuard.toolCallsUsed()}/$limit"
            },
            observeProviderEvent = { event -> if (event is ProviderEvent.Usage) lastUsage = event.usage },
        )
        config = admission.afterExtensions(extensions::tools)
        val emitEvent: (AgentEvent) -> Unit = { event ->
            if (event is AgentEvent.RoundStarted) requestPublication.beginRound(event.round)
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
        if (!compactOnly && !rewriteReply && !textOnlyFallback) {
            extensions.processDirectReply(
                runController.workflowPolicy?.mode, messages, systemCount, config.knownContextWindow,
                initialRound, operationId, runController, budgetGuard, onEvent, emitEvent, onTranscript,
            )?.let { return it }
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
                    runtimeSummary = platformSummary(capabilities),
                )
            },
            candidateTools = ::toolsFor,
            prepare = extensions::prepare,
            extensionTools = extensions::tools,
            revalidatePublished = { schemas ->
                appendSelfTools(io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load()
                    .filterSchemas(toolFilter?.invoke(schemas) ?: schemas))
            },
        )
        val loop = AgentLoop(
            onDeviceAdditionalTools = selfToolNames,
            localChatSelection = if (!localChat) null else { schemas, userText ->
                val recentUsed = LocalChatToolSchemaSelection.recentlyUsed(messages, transcript)
                appendSelfTools(LocalChatToolSchemaSelection.select(
                    schemas, userText.ifBlank { prompt }, promptInjection.recommendedTools,
                    lazyToolCatalog?.activeToolIds().orEmpty() + recentUsed, skillContext.selectedSkillIds.isNotEmpty(),
                ))
            },
            embeddedModel = embedded,
            transcript = transcript,
            systemCount = systemCount,
            currentSystemCount = { publication.systemCount },
            operationId = operationId,
            onContextSnapshot = { snapshot -> runHistory.durableSnapshot(snapshot)?.let(onContextSnapshot) },
            onTranscript = onTranscript,
            sessionId = sessionId,
            config = config,
            messages = messages,
            tools = tools,
            provider = auditedProvider,
            toolExecutor = requestPublication.guardedExecutor(
                executor = toolExecutor,
                boundaryDenial = { name ->
                    if (name in selfToolNames || io.github.mangi.nexo.agent.runtime.AgentBoundaryStore.load().allowsPublished(name, discoveryNames)) null
                    else io.github.mangi.nexo.agent.tool.ToolCapabilityDenial.from("GLOBAL_TOOL_BOUNDARY_DENIED").toJson()
                },
                capabilityDenial = { name ->
                    AgentToolRequirements.find(name)?.let { capabilitiesProvider().denial(name)?.toJson() }
                },
                discoveryDenial = lazyToolCatalog?.let { it::dispatchDenial },
                discovery = lazyToolCatalog?.let { it::execute },
            ),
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
            projectRoleMessages = roleplayContext?.let { it::projectMessages },
            initialSupplementIndex = initialSupplementIndex,
            initialRound = initialRound,
            toolsForRound = {
                val capabilities = capabilitiesProvider()
                if (liveSummary != null) liveSummary = platformSummary(capabilities)
                publication.forRound(capabilities)
            },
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
        return loop.runAndSettle(
            compactOnly, compactionSelection, compactionSelections,
            durableSnapshot = runHistory::durableSnapshot,
            replayVerdict = NexoToolDescriptors::replayVerdict,
            finishExtensions = if (compactOnly || rewriteReply || textOnlyFallback) null else extensions::finished,
        )
    }
}
